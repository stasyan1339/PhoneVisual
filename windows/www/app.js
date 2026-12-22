import { setupAutoDvr } from './auto-dvr.js';
import { createRadio } from './engine/radio.js';

const byId = id => document.getElementById(id);
const video = byId('video');
const videoAspect = byId('videoAspect');
const screen = byId('screen');
let detectedAspect = '16:9';
let frameSize = null;
const savedAspect = localStorage.getItem('phonevisual.videoAspect');
if (savedAspect === '4:3' || savedAspect === '16:9') videoAspect.value = savedAspect;

function applyVideoAspect() {
  screen.dataset.aspect = videoAspect.value === 'auto' ? detectedAspect : videoAspect.value;
}

videoAspect.onchange = () => {
  localStorage.setItem('phonevisual.videoAspect', videoAspect.value);
  applyVideoAspect();
};
applyVideoAspect();
const osd = byId('osd');
const ctx = osd.getContext('2d');
const snow = byId('snow');
const noiseContext = snow.getContext('2d', { alpha: false });
const noiseImage = noiseContext.createImageData(snow.width, snow.height);
let noiseTimer = null, bankCount = null, lastBankAt = -Infinity;
const profile = new URL(location.href);
const hosted = document.documentElement.dataset.hosted === 'true';
const browserProblem = !isSecureContext ? 'Откройте сайт по HTTPS'
  : !navigator.usb ? 'Нужен браузер с WebUSB: Chrome или Edge на ПК, Chrome или Vanadium на Android'
  : !crossOriginIsolated ? 'На хостинге нужны заголовки COOP и COEP для запуска приёмника'
  : !video.transferControlToOffscreen ? 'Обновите браузер: нужен OffscreenCanvas' : null;
if (hosted) {
  byId('exit').hidden = true;
  byId('analogRate').querySelector('[value="1"]').remove();
  byId('pictureQuality').closest('label').hidden = true;
  byId('analogRate').closest('label').hidden = true;
  byId('androidDownload').hidden = false;
  byId('webHud').hidden = false;
  byId('fmWidth').closest('label').hidden = true;
  byId('hardware').textContent = browserProblem || 'Подключите адаптер по USB 3. На Android используйте OTG.';
  if (browserProblem) {
    byId('message').textContent = browserProblem;
    byId('empty').textContent = browserProblem;
    throw new Error(browserProblem);
  }
}
const nativeAvailable = !hosted && await fetch('/api/native-radio')
  .then(response => response.json())
  .then(info => info.available === true)
  .catch(() => false);
if (nativeAvailable && !profile.searchParams.has('rx') && !profile.searchParams.has('fm')) {
  profile.searchParams.set('rx', 'native');
  history.replaceState(null, '', profile);
}
const nativeRx = !hosted && profile.searchParams.get('rx') === 'native';
const offsetTuning = byId('offsetTuning');
offsetTuning.checked = localStorage.getItem('phonevisual.offsetTuning') !== 'off';
if (nativeRx) {
  byId('analogRate').value = '2';
  byId('analogRate').querySelector('[value="1"]').textContent = '40 MS/s';
  byId('offsetControl').hidden = false;
  byId('fmWidth').closest('label').hidden = true;
}
const fmWidth = !hosted && profile.searchParams.get('fm') === 'wide' ? 'wide' : 'auto';
byId('fmWidth').value = fmWidth;
const worker = new Worker('./engine/worker.js?fm=' + fmWidth + (nativeRx ? '&rx=native' : ''), { type: 'module' });
const radio = createRadio(worker, nativeRx ? { timeoutMs: 30000 } : undefined);
const filters = [
  { vendorId: 0x2357, productId: 0x0138 },
  { vendorId: 0x2357, productId: 0x012d },
  { vendorId: 0x2357, productId: 0x0115 },
  { vendorId: 0x0bda, productId: 0xb812 }
];
const channelList = (band, frequencies) => frequencies.map((mhz, i) => [band + (i + 1), mhz]);
const race = channelList('R', [5658, 5695, 5732, 5769, 5806, 5843, 5880, 5917]);
const low = channelList('L', [5362, 5399, 5436, 5473, 5510, 5547, 5584, 5621]);
const analogBands = {
  A: ['Boscam A', channelList('A', [5865, 5845, 5825, 5805, 5785, 5765, 5745, 5725])],
  B: ['Boscam B', channelList('B', [5733, 5752, 5771, 5790, 5809, 5828, 5847, 5866])],
  E: ['Boscam E', channelList('E', [5705, 5685, 5665, 5645, 5885, 5905, 5925, 5945])],
  F: ['Fat Shark / Airwave', channelList('F', [5740, 5760, 5780, 5800, 5820, 5840, 5860, 5880])],
  R: ['Raceband', race],
  L: ['Lowband', low]
};
const hdzBands = {
  R: ['Raceband', race],
  L: ['Lowband', low],
  other: ['E / F', [['E1', 5705], ['F1', 5740], ['F2', 5760], ['F4', 5800]]]
};
const modes = {
  0: { bands: analogBands, band: 'F', channel: analogBands.F[1][3] },
  1: { bands: hdzBands, band: 'R', channel: race[0] }
};
let connected = false, busy = false, switching = false;
let scan = null, resultKey = null, usbTest = null;
let watchStartedAt = null, stableSince = null, lastRecoveryAt = -Infinity, retries = 0;
const STALL_MS = 3000;
const RETRY_COOLDOWN_MS = 8000;
const STABLE_MS = 5000;
const mode = () => modes[byId('signal').value];
const isAnalog = () => byId('signal').value === '0';
let cleanAvailable = true, concealedFrames = 0;
function updatePictureQuality() {
  screen.dataset.digital = String(!isAnalog());
  radio.post({ t: 'quality', clean: cleanAvailable && isAnalog() && (hosted || byId('pictureQuality').value === 'clean') });
}

const rateChoice = () => isAnalog() && (hosted || byId('analogRate').value !== '1') ? 2 : 1;

function restoreChannel() {
  try {
    const saved = JSON.parse(sessionStorage.getItem('phonevisual-channel') || 'null');
    const config = modes[saved?.signal];
    if (!config || !(saved.band in config.bands) || !Array.isArray(saved.channel) ||
        typeof saved.channel[0] !== 'string' || !Number.isFinite(saved.channel[1]) ||
        saved.channel[1] < 5000 || saved.channel[1] > 6000) return;
    byId('signal').value = saved.signal;
    config.band = saved.band;
    config.channel = saved.channel;
  } catch {
    // The channel selector still works when browser storage is unavailable.
  }
}

function rememberChannel() {
  try {
    sessionStorage.setItem('phonevisual-channel', JSON.stringify({
      signal: byId('signal').value, band: mode().band, channel: mode().channel
    }));
  } catch {
    // In-memory selection is enough for the current session.
  }
}

function renderBands() {
  const { bands, band } = mode();
  const control = byId('band');
  control.replaceChildren(...Object.entries(bands)
    .map(([value, [label]]) => new Option(label, value)));
  control.value = band;
}

let ready = false, locked = false, osdState = null, font = null, recorder = null;
const message = text => { byId('message').textContent = text; };

function updateSignalMeter(id, db) {
  const meter = byId(id);
  const known = Number.isFinite(db) && db > -99;
  meter.value = known ? Math.max(0, Math.min(db, 40)) : 0;
  meter.title = known ? db.toFixed(1) + ' dB SNR' : 'Нет данных';
}

function dial() {
  {
    const [channel, frequency] = mode().channel;
    byId('hudChannel').textContent = channel;
    byId('hudFrequency').textContent = frequency + ' МГц';
  }
  const view = byId('dial');
  view.querySelectorAll('button').forEach(button => button.remove());
  const { bands, band, channel } = mode();
  const list = bands[band][1];
  list.forEach((choice, index) => {
    const angle = 2 * Math.PI * index / list.length;
    const button = document.createElement('button');
    button.className = 'channel';
    button.style.left = (50 + 36 * Math.sin(angle)) + '%';
    button.style.top = (50 - 36 * Math.cos(angle)) + '%';
    button.textContent = choice[0];
    button.title = choice[1] + ' МГц';
    button.setAttribute('aria-pressed', String(choice[0] === channel[0] && choice[1] === channel[1]));
    button.onclick = () => select(choice).catch(e => message(e.message));
    view.append(button);
  });
  byId('channel').textContent = channel[0];
  byId('frequency').textContent = channel[1] + ' МГц';
}

async function select(choice) {
  if (usbTest) return;
  scan = null;
  mode().channel = choice;
  rememberChannel();
  renderScanControls();
  dial();
  if (!connected) return;
  watchStartedAt = null;
  resetIq();
  setLock(false);
  osdState = null;
  paintOsd();
  await command('diversity ' + (isAnalog() ? byId('diversity').value : '0'));
  if (isAnalog()) {
    await command('watchrate ' + rateChoice());
    if (nativeRx) await command('offset ' + Number(rateChoice() === 1 && offsetTuning.checked));
    await command('comb ' + (byId('comb').checked ? '1' : '0'));
  }
  await command('watch ' + (choice[1] * 1_000_000) + ' ' + byId('signal').value);
  watchStartedAt = performance.now();
}

const pilotBands = {0:'R', 1:'A', 2:'B', 3:'E', 4:'F', 5:'L', 14:'R', 22:'L', 15:'other', 16:'other'};
let tuningPilot = false;
let syncedPilot = null;

window.addEventListener('picture:pilot', async ({detail: pilot}) => {
  const status = byId('syncStatus');
  const frequency = pilot.freq;
  if (!Number.isInteger(frequency) || frequency < 5000 || frequency > 6000 ||
      tuningPilot || busy || switching || usbTest) return;
  const signal = Number(pilot.band) >= 14 ? '1' : '0';
  if (recorder || scan) return;
  const desired = modes[signal];
  const band = desired.bands[pilotBands[pilot.band]] ? pilotBands[pilot.band] : desired.band;
  const channels = desired.bands[band][1];
  const choice = channels.find(channel => channel[1] === frequency) ??
    [pilot.band === 15 ? 'E1' : 'CH', frequency];
  const key = [signal, band, frequency].join(':');
  const selected = (connected ? 'Приёмник настроен: ' : 'Подключите USB для канала ') + choice[0] + ' · ' + frequency + ' МГц';
  if (syncedPilot === key && mode() === desired && desired.band === band && desired.channel[1] === frequency) {
    status.textContent = selected;
    return;
  }

  tuningPilot = true;
  try {
    byId('signal').value = signal;
    desired.band = band;
    renderBands();
    updatePictureQuality();
    await select(choice);
    syncedPilot = key;
    status.textContent = selected;
  } catch (error) {
    syncedPilot = null;
    status.textContent = 'Ошибка настройки канала: ' + error.message;
  } finally {
    tuningPilot = false;
  }
});

async function command(text) {
  const response = await radio.cmd(text);
  if (nativeRx && !response.ok && text === 'open' && response.text.includes('permission denied opening the adapter')) {
    throw new Error('WinUSB отказал в доступе. Закройте другие окна PhoneVisual и приложения, использующие этот адаптер, затем повторите подключение.');
  }
  if (!response.ok) throw new Error(response.text);
  return response.text;
}

function resetIq() {
  bankCount = null;
  lastBankAt = -Infinity;
  stableSince = null;
}

function drawSnow() {
  for (let i = 0; i < noiseImage.data.length; i += 4) {
    const gray = 25 + Math.floor(Math.random() * 190);
    noiseImage.data[i] = noiseImage.data[i + 1] = noiseImage.data[i + 2] = gray;
    noiseImage.data[i + 3] = 255;
  }
  noiseContext.putImageData(noiseImage, 0, 0);
}

function renderIq() {
  const active = connected && performance.now() - lastBankAt < 1200;
  const visible = active && !locked && byId('signal').value === '0';
  if (visible && noiseTimer === null) {
    drawSnow();
    noiseTimer = setInterval(drawSnow, 40);
  } else if (!visible && noiseTimer !== null) {
    clearInterval(noiseTimer);
    noiseTimer = null;
  }
  snow.hidden = !visible;
  byId('screen').dataset.snow = String(visible);
  byId('empty').textContent = visible
    ? "Нет видеосинхронизации · снег нарисован"
    : connected ? "Поиск сигнала на выбранном канале" : "Подключите приёмник и выберите канал";
  const indicator = byId('iq');
  indicator.hidden = !connected;
  indicator.textContent = active
    ? "I/Q поступают · USB-блоков: " + bankCount.toLocaleString()
    : lastBankAt === -Infinity && (watchStartedAt === null || performance.now() - watchStartedAt < STALL_MS)
      ? "I/Q · ожидание первых блоков"
      : "I/Q · нет свежих блоков";
}

function renderScanControls() {
  byId('scan').disabled = !connected || !!recorder || !!usbTest;
  byId('usbTest').disabled = !connected || !!recorder || !!scan || !!usbTest;
  byId('scan').textContent = scan ? 'Отменить поиск' : 'Автопоиск';
  byId('band').disabled = byId('signal').disabled = busy || !!scan || !!usbTest;
  byId('analogControls').hidden = !isAnalog();
  byId('fmWidth').disabled = busy || !!scan || !!usbTest || !!recorder;
  const singlePath = nativeRx && rateChoice() === 1;
  byId('analogRate').disabled = byId('comb').disabled = busy || !!scan || !!usbTest || !!recorder;
  byId('diversity').disabled = byId('analogRate').disabled || singlePath;
  byId('diversity').hidden = singlePath;
  byId('diversity').closest('label').hidden = singlePath;
  byId('diversityNote').hidden = !singlePath;
  offsetTuning.disabled = byId('analogRate').disabled || rateChoice() !== 1;
}

async function startScan() {
  if (!connected || recorder || usbTest) return;
  if (scan) {
    scan.cancelled = true;
    await command('stop');
    return;
  }
  const analog = byId('signal').value === '0';
  const task = { kind: analog ? 'analog' : 'hdzero', started: performance.now(), seen: false, cancelled: false };
  scan = task;
  watchStartedAt = null;
  resultKey = null;
  byId('scanPanel').hidden = false;
  byId('scanResults').replaceChildren();
  byId('scanProgress').textContent = 'Начинаю…';
  renderScanControls();
  resetIq();
  setLock(false);
  try { await command('scan ' + (analog ? 1 : 2) + ' 0 0'); }
  catch (error) {
    if (scan === task) scan = null;
    renderScanControls();
    byId('scanProgress').textContent = error.message;
  }
}

function pilotChannel(pilot) {
  const match = Object.entries(mode().bands).find(([, [, channels]]) =>
    channels.some(([name, mhz]) => name === pilot.name && Math.abs(mhz - pilot.mhz) <= 4));
  if (match) {
    mode().band = match[0];
    renderBands();
  }
  return [pilot.name || 'Частота', pilot.mhz];
}

function updateScan(status) {
  const task = scan;
  if (!task) return;
  const elapsed = performance.now() - task.started;
  if (status.mode === 'scan') task.seen = true;
  if (!task.seen && elapsed < 1250 && !task.cancelled) return;
  const hits = (status.pilots || []).filter(p => p.kind === task.kind &&
    Number.isFinite(p.mhz) && p.age_s <= Math.floor(elapsed / 1000));
  const key = JSON.stringify(hits.map(p => [p.mhz, p.name, p.std, p.bars]));
  if (key !== resultKey) {
    resultKey = key;
    byId('scanResults').replaceChildren(...hits.map(p => {
      const button = document.createElement('button');
      button.textContent = [p.name, Number(p.mhz.toFixed(3)) + ' МГц', p.std].filter(Boolean).join(' · ');
      button.onclick = () => select(pilotChannel(p)).catch(e => message(e.message));
      return button;
    }));
  }
  if (status.mode === 'scan') {
    byId('scanProgress').textContent = Math.min((status.scan_step || 0) + 1, status.scan_steps || 0) +
      ' / ' + (status.scan_steps || '…') + ' · найдено: ' + hits.length;
    return;
  }
  scan = null;
  renderScanControls();
  byId('scanProgress').textContent = task.cancelled
    ? 'Поиск остановлен'
    : hits.length ? 'Найдено: ' + hits.length : 'Сигналы не найдены';
  if (status.watch?.kind === task.kind && Number.isFinite(status.watch.mhz)) {
    mode().channel = pilotChannel(status.watch);
    watchStartedAt = performance.now();
    rememberChannel();
    dial();
  }
}

async function startUsbTest() {
  if (!connected || scan || recorder || usbTest) return;
  const task = { seen: false, timer: null, rate: rateChoice() };
  const duration = nativeRx ? 20 : 5;
  const timeout = duration + 10;
  usbTest = task;
  watchStartedAt = null;
  const detail = byId('testDetails');
  detail.hidden = false;
  detail.textContent = 'Тест I/Q · ' + (task.rate === 2 ? 20 : 40) + ' MS/s · ожидание блоков…';
  renderScanControls();
  resetIq();
  setLock(false);
  task.timer = setTimeout(() => {
    if (usbTest === task) finishUsbTest('Тест I/Q · поток не завершил тест за ' + timeout + ' секунд');
  }, timeout * 1000);
  try { await command('test ' + task.rate + ' ' + duration); }
  catch (error) {
    if (usbTest === task) finishUsbTest(error.message);
  }
}

function finishUsbTest(text, resume = true) {
  clearTimeout(usbTest?.timer);
  usbTest = null;
  byId('testDetails').textContent = text;
  renderScanControls();
  if (resume && connected) select(mode().channel).catch(error => message(error.message));
}

function renderReceiver(status, watching) {
  const box = byId('rxDetails');
  box.hidden = false;
  const pieces = [
    'RX ' + (status.rx_state || '—'),
    'I/Q ' + (status.banks ?? '—'),
    'RF ' + (status.fs > 0 ? status.fs / 1e6 + ' MS/s' : '—'),
    'USB drops ' + (status.dropped ?? '—'),
    'restarts ' + (status.restarts ?? '—')
  ];
  if (nativeRx) pieces.push('I/Q пропуски ' + (status.stream_dropped ?? '—'));
  if (watching) {
    pieces.push(status.watch.mhz + ' МГц');
    if (nativeRx && status.centre_hz > 0) pieces.push('центр ' + status.centre_hz / 1e6 + ' МГц');
    if (isAnalog() && status.video?.std && status.video.locked) {
      pieces.push(status.video.std + (status.video.colour ? ' · цвет захвачен' : ' · нет захвата цвета'));
    }
    if (isAnalog() && Number.isFinite(status.video?.lock))
      pieces.push('HSync ' + Math.round(100 * status.video.lock) + '%' + (status.video.holding ? ' (hold)' : ''));
    if (isAnalog() && Number.isFinite(status.video?.losses)) pieces.push('sync losses ' + status.video.losses);
    if (Array.isArray(status.ant_snr_db)) pieces.push('SNR A/B ' + status.ant_snr_db.join(' / ') + ' dB');
    if (isAnalog() && concealedFrames > 0) pieces.push('concealed ' + concealedFrames);
    if (isAnalog() && status.video?.filter_mhz > 0) pieces.push('FM filter ' + status.video.filter_mhz + ' MHz');
    if (Number.isFinite(status.gain_db) && status.gain_db >= 0)
      pieces.push('Gain ' + status.gain_db + ' dB' + (status.gain_auto ? ' (auto)' : ''));
    if (isAnalog() && rateChoice() === 1) {
      if (status.fallback === true) pieces.push('40 → 20 MS/s (USB)');
      else if (nativeRx && status.fs === 40_000_000) pieces.push('Тракт A');
      else if (status.fs > 0 && status.fs !== 40_000_000) pieces.push('40 MS/s запрошено');
    }
    if (Number.isFinite(status.snr_db)) pieces.push('SNR ' + status.snr_db + ' dB');
    if (Number.isFinite(status.evm_db)) pieces.push('EVM ' + status.evm_db + ' dB');
    if (status.hdz_format) pieces.push(status.hdz_format + (status.hdz_decoded === false ? ' (unsupported)' : ''));
  }
  if (status.rx_error || status.last_fault) pieces.push(status.rx_error || status.last_fault);
  box.textContent = pieces.join(' · ');
  if (!usbTest) return;
  if (status.mode === 'test') usbTest.seen = true;
  if (!usbTest.seen || !status.test) return;
  const t = status.test;
  const throughput = t.seconds > 0 ? (t.banks * 8192 / t.seconds / 1e6).toFixed(1) : '—';
  const text = 'I/Q · ' + throughput + ' MS/s · ' + t.banks + ' / ' + t.expected +
    ' блоков · разрывов последовательности: ' + t.seq_gaps + ' · перезапусков: ' + t.restarts;
  if (t.done) finishUsbTest(text);
  else byId('testDetails').textContent = text;
}

function setLock(value) {
  locked = value;
  byId('lock').textContent = locked ? 'Сигнал захвачен' : connected ? 'Поиск сигнала' : 'Ожидание приёмника';
  byId('empty').hidden = locked;
  byId('lock').dataset.active = String(locked);
  byId('webHud').hidden = !(locked || recorder);
  byId('record').disabled = !locked && !recorder;
  renderIq();
  if (!locked) {
    byId('fps').textContent = '— fps';
    {
      byId('hudFps').textContent = '— fps';
      byId('hudDelay').textContent = '— мс';
      updateSignalMeter('hudA');
      updateSignalMeter('hudB');
    }
  }
}

function renderConnection() {
  byId('connect').disabled = !ready || busy || connected || (!nativeRx && !navigator.usb);
  byId('stop').disabled = !connected;
  if (!connected) {
    watchStartedAt = null;
    resetIq();
    if (usbTest) finishUsbTest('I/Q · USB disconnected', false);
    byId('rxDetails').hidden = true;
    if (scan) {
      scan = null;
      byId('scanProgress').textContent = 'Приёмник отключён';
    }
  }
  renderScanControls();
  setLock(false);
}

async function probe() {
  if (hosted) {
    try {
      const devices = (await navigator.usb.getDevices()).filter(isAdapter);
      const hex = n => n.toString(16).padStart(4, '0');
      byId('hardware').textContent = devices.length
        ? devices.map(d => (d.productName || 'USB') + ' · ' + hex(d.vendorId) + ':' + hex(d.productId)
          + ' · USB REV ' + [d.usbVersionMajor, d.usbVersionMinor, d.usbVersionSubminor].join('.')).join('\n')
        : 'Разрешите доступ кнопкой «Подключить USB». Для телефона используйте USB 3 OTG.';
    } catch (error) {
      byId('hardware').textContent = 'WebUSB · ' + error.message;
    }
    return [];
  }
  try {
    const response = await fetch('/api/usb');
    if (!response.ok) throw new Error('HTTP ' + response.status);
    const adapters = await response.json();
    byId('hardware').textContent = adapters.length
      ? adapters.map(item => item.name + ' · ' + item.id + ' · USB REV ' + (item.revision || '—') +
        ' · ' + (item.speed || 'скорость не определена') + ' · ' + (item.driver || 'драйвер не определён')).join('\n')
      : 'Совместимый USB-адаптер не обнаружен';
    return adapters;
  } catch (error) {
    byId('hardware').textContent = 'Диагностика недоступна · ' + error.message;
    return [];
  }
}

let releaseUsbLock = null;
function acquireUsbLock() {
  if (!navigator.locks) return Promise.resolve();
  return new Promise((resolve, reject) => {
    navigator.locks.request('phonevisual-usb-receiver', { ifAvailable: true }, lock => {
      if (!lock) {
        reject(new Error('Приёмник уже используется в другом окне PhoneVisual.'));
        return;
      }
      return new Promise(release => {
        releaseUsbLock = release;
        resolve();
      });
    }).catch(reject);
  });
}

function unlockUsb() {
  releaseUsbLock?.();
  releaseUsbLock = null;
}

async function connect() {
  if (busy || connected) return;
  retries = 0;
  lastRecoveryAt = -Infinity;
  busy = true;
  renderConnection();
  try {
    if (!nativeRx) {
      const paired = await navigator.usb.getDevices();
      if (!paired.some(isAdapter)) await navigator.usb.requestDevice({ filters });
    }
    await radio.ready();
    await acquireUsbLock();
    message('Открываю USB-приёмник…');
    switching = true;
    const switched = nativeRx ? '' : await command('usb3');
    if (/^requested\b/i.test(switched)) {
      message('Жду, пока адаптер появится в USB 3…');
      const deadline = performance.now() + 5000;
      let superspeedListed = false;
      while (performance.now() < deadline) {
        const devices = await navigator.usb.getDevices();
        superspeedListed = devices.some(device => isAdapter(device) && device.usbVersionMajor >= 3);
        if (superspeedListed) break;
        await new Promise(resolve => setTimeout(resolve, 250));
      }
      if (!superspeedListed) {
        message('После переключения адаптер пока недоступен. Нажмите «Подключить USB» и выберите Archer снова. Если его нет в списке, переподключите OTG.');
        return;
      }
    }
    const speed = await command('open');
    if (speed === 'USB 2') {
      await command('close');
      message('Archer остался на USB 2 (480 Мбит/с). Переподключите его напрямую к другому порту USB 3 и повторите подключение.');
      return;
    }
    connected = true;
    message(speed + ' · приёмник открыт');
    await select(mode().channel);
  } catch (error) {
    if (connected) await radio.cmd('close').catch(() => {});
    connected = false;
    const info = await probe();
    const granted = !nativeRx && (await navigator.usb.getDevices().catch(() => [])).some(isAdapter);
    const windows = /^Win/i.test(navigator.userAgentData?.platform || navigator.platform);
    if (info.some(item => item.driver?.toLowerCase() === 'rtlwlanu')) {
      message('Windows использует сетевой драйвер Realtek. Для прямого доступа нужен WinUSB для этого адаптера.');
    } else if (!nativeRx && /rtw_read|iostream_category/i.test(error.message)) {
      message(granted
        ? 'Archer виден браузеру, но не ответил на USB-команду при запуске. Переподключите Archer через USB 3 OTG и подключите его снова.'
        : 'Связь с Archer потеряна при запуске. Переподключите OTG и заново выберите адаптер в браузере.');
    } else if (granted && /adapter not found|failed to open|access denied/i.test(error.message)) {
      message(windows
        ? 'Браузер видит адаптер, но USB-движок не смог его открыть. Проверьте драйвер WinUSB именно для Archer и закройте другие программы приёма.'
        : 'Браузер видит адаптер, но USB-движок не смог его открыть. Проверьте разрешение USB и закройте другие программы приёма.');
    } else {
      message(error.name === 'NotFoundError' ? 'Устройство не выбрано или не доступно через WebUSB' : error.message);
    }
  } finally {
    if (!connected) unlockUsb();
    busy = false;
    switching = false;
    renderConnection();
    void probe();
  }
}

async function recoverStream(reason, lowerRate = false) {
  if (busy || !ready || !connected || scan || (usbTest && !lowerRate)) return;
  retries++;
  lastRecoveryAt = performance.now();
  busy = true;
  connected = false;
  if (lowerRate) byId('analogRate').value = '2';
  if (usbTest) finishUsbTest('40 MS/s: ' + reason, false);
  if (recorder?.state === 'recording') recorder.stop();
  renderConnection();
  message(lowerRate ? '40 → 20 MS/s · переоткрываю USB…' :
    'I/Q · переоткрываю USB: ' + reason);
  try {
    await command('close');
    const speed = await command('open');
    if (speed !== 'USB 3') throw new Error(speed);
    connected = true;
    await select(mode().channel);
    message((lowerRate ? '40 → 20 MS/s' : mode().channel[1] + ' МГц') +
      ' · USB переоткрыт, ожидание I/Q');
  } catch (error) {
    await radio.cmd('close').catch(() => {});
    connected = false;
    unlockUsb();
    message('Не удалось восстановить поток: ' + error.message);
  } finally {
    busy = false;
    renderConnection();
    void probe();
  }
}

function isAdapter(device) {
  return filters.some(id => device.vendorId === id.vendorId && device.productId === id.productId);
}

async function stop() {
  if (!connected) return;
  if (recorder?.state === 'recording') recorder.stop();
  connected = false;
  renderConnection();
  try { await command('close'); message('Приём остановлен'); }
  catch (error) { message(error.message); }
  finally { unlockUsb(); }
}

function paintOsd() {
  ctx.clearRect(0, 0, osd.width, osd.height);
  if (!locked || !byId('showOsd').checked || byId('signal').value !== '1' || !font || !osdState) return;
  const { cols, rows, cells } = osdState;
  if (!(cols > 0 && cols <= 53 && rows > 0 && rows <= 20 && cells?.length >= cols * rows)) return;
  const x = cols === 50 ? 20 : (1280 - cols * 24) / 2;
  const y = rows === 18 ? 40 : (720 - rows * 36) / 2;
  for (let row = 0; row < rows; row++) for (let col = 0; col < cols; col++) {
    const glyph = cells[row * cols + col] & 511;
    if (glyph) ctx.drawImage(font, (glyph % 16) * 24, Math.floor(glyph / 16) * 36, 24, 36,
      x + col * 24, y + row * 36, 24, 36);
  }
}

async function loadFont() {
  const bitmap = await createImageBitmap(await (await fetch('BTFL_000.bmp')).blob());
  font = new OffscreenCanvas(bitmap.width, bitmap.height);
  const c = font.getContext('2d');
  c.drawImage(bitmap, 0, 0);
  bitmap.close();
  const raw = c.getImageData(0, 0, font.width, font.height);
  for (let i = 0; i < raw.data.length; i += 4) {
    if (raw.data[i] === 127 && raw.data[i + 1] === 127 && raw.data[i + 2] === 127) raw.data[i + 3] = 0;
  }
  c.putImageData(raw, 0, 0);
  paintOsd();
}

function dvrOverlay() {
  const text = id => byId(id).textContent.trim();
  const hud = {
    title: [text('hudChannel'), text('hudFrequency'), isAnalog() ? 'Аналог' : 'HDZero', text('hudRecording')].filter(Boolean).join(' · '),
    stats: [text('hudFps'), text('hudDelay')].join(' · '),
    signal: 'SNR 1: ' + textSignal('hudA') + ' · 2: ' + textSignal('hudB'),
  };
  const race = byId('raceOverlay').hidden ? null : {
    pilot: text('racePilot'),
    clock: text('raceClock'),
    laps: [text('raceMetricLabel') + ' ' + text('raceMetric'),
      'Последний ' + text('raceLast'), 'Лучший ' + text('raceBest')],
    format: text('raceFormat'),
    leader: text('raceLeader'),
  };
  return {receiver: hud, race, sourceAspect: byId('screen').dataset.aspect};
}

function textSignal(id) {
  const signal = byId(id).title;
  return signal.endsWith(' dB SNR') ? signal.replace(' dB SNR', ' дБ') : '—';
}

setupAutoDvr(radio, () => ({
  locked,
  frequency: mode().channel[1],
  signal: byId('signal').value,
  overlay: dvrOverlay(),
}));

function capture() {
  if (recorder?.state === 'recording') {
    recorder.stop();
    return;
  }
  if (!locked || recorder) return;
  if (!frameSize) throw new Error('DVR ожидает первый кадр');
  const aspect = screen.dataset.aspect;
  const [aspectWidth, aspectHeight] = aspect === '4:3' ? [4, 3] : [16, 9];
  // Round up to even encoder dimensions without reducing either source dimension.
  const units = 2 * Math.ceil(Math.max(frameSize.width / aspectWidth, frameSize.height / aspectHeight) / 2);
  const output = document.createElement('canvas');
  output.width = aspectWidth * units;
  output.height = aspectHeight * units;
  const type = ['video/mp4;codecs=avc1.420034', 'video/mp4', 'video/webm;codecs=vp9', 'video/webm']
    .find(candidate => MediaRecorder.isTypeSupported(candidate));
  if (!type) throw new Error('У браузера нет поддерживаемого видеокодировщика');
  const target = output.transferControlToOffscreen();
  const stream = output.captureStream();
  let instance;
  try {
    const bitrate = Math.ceil(16_000_000 * target.width * target.height / (frameSize.width * frameSize.height));
    instance = new MediaRecorder(stream, { mimeType: type, videoBitsPerSecond: bitrate });
    const chunks = [];
    instance.ondataavailable = event => { if (event.data.size) chunks.push(event.data); };
    instance.onerror = event => { byId('recordState').textContent = event.error?.message || 'Ошибка записи'; };
    instance.onstop = () => {
      radio.post({ t: 'dvr' });
      stream.getTracks().forEach(track => track.stop());
      recorder = null;
      renderScanControls();
      byId('record').textContent = '● DVR';
      byId('record').dataset.active = 'false';
      byId('record').disabled = !locked;
      if (!chunks.length) return;
      const mime = instance.mimeType || type;
      const url = URL.createObjectURL(new Blob(chunks, { type: mime }));
      const save = document.createElement('a');
      save.href = url;
      save.download = 'PhoneVisual-' + aspect.replace(':', 'x') + '-' + new Date().toISOString().replaceAll(':', '-') + (mime.includes('mp4') ? '.mp4' : '.webm');
      save.click();
      setTimeout(() => URL.revokeObjectURL(url), 30000);
      byId('recordState').textContent = save.download;
    };
    instance.start(1000);
    radio.post({ t: 'dvr', canvas: target }, [target]);
  } catch (error) {
    stream.getTracks().forEach(track => track.stop());
    throw error;
  }
  recorder = instance;
  {
    const started = performance.now();
    const indicator = byId('hudRecording');
    indicator.hidden = false;
    const tick = () => {
      const seconds = Math.floor((performance.now() - started) / 1000);
      indicator.textContent = '● DVR ' + Math.floor(seconds / 60) + ':' + String(seconds % 60).padStart(2, '0');
    };
    tick();
    const timer = setInterval(tick, 250);
    instance.addEventListener('stop', () => {
      clearInterval(timer);
      indicator.hidden = true;
    }, { once: true });
  }
  renderScanControls();
  byId('record').dataset.active = 'true';
  byId('record').textContent = '■ Сохранить DVR';
  byId('recordState').textContent = 'Запись · ' + aspect;
}

const canvas = video.transferControlToOffscreen();
radio.post({ t: 'canvas', canvas }, [canvas]);
radio.on('frame-size', event => { frameSize = event; });
radio.on('quality', event => {
  if (event.available) return;
  cleanAvailable = false;
  byId('pictureQuality').value = 'original';
  byId('pictureQuality').disabled = true;
  updatePictureQuality();
  byId('pictureQuality').title = 'WebGL2 недоступен';
  if (hosted) byId('pictureWarning').hidden = false;
});
radio.on('painted', event => {
  concealedFrames = event.hidden ?? 0;
  byId('hudDelay').textContent = locked && event.n
    ? event.ms.toFixed(1) + ' мс' : '— мс';
});
radio.on('status', event => {
  if (!connected) return;
  const status = event.st;
  if (!status) return;
  updateScan(status);
  const expectedKind = byId('signal').value === '0' ? 'analog' : 'hdzero';
  const watching = status?.watch?.kind === expectedKind && Math.abs(status.watch.mhz - mode().channel[1]) < 0.002;
  const receiving = nativeRx ? status.mode === 'watch' : watching;
  if (!receiving || !Number.isSafeInteger(status?.banks)) {
    resetIq();
  } else {
    if (bankCount !== null && status.banks > bankCount) {
      const now = performance.now();
      if (stableSince === null || now - lastBankAt >= 1200) stableSince = now;
      if (now - stableSince >= STABLE_MS) retries = 0;
      lastBankAt = now;
    }
    if (bankCount !== null && status.banks < bankCount) lastBankAt = -Infinity;
    bankCount = status.banks;
  }
  renderReceiver(status, watching);
  if (!nativeRx && !busy && isAnalog() && rateChoice() === 1 && status.rx_state === 'error') {
    void recoverStream(status.rx_error || status.last_fault || 'RX error', true);
    return;
  }
  const terminalError = nativeRx ? status.wedged === true : watching && status.rx_state === 'error';
  if (terminalError && !busy && !scan && !usbTest &&
      retries < 2 && performance.now() - lastRecoveryAt >= RETRY_COOLDOWN_MS) {
    void recoverStream(status.rx_error || status.last_fault || 'RX error');
    return;
  }
  setLock(watching && status.watch.locked === true &&
    (performance.now() - lastBankAt < 1200 ||
      (watchStartedAt !== null && performance.now() - watchStartedAt < 1200)));
  if (locked) byId('fps').textContent = Number(status.watch.fps || 0).toFixed(1) + ' fps';
  if (locked) {
    byId('hudFps').textContent = byId('fps').textContent;
    const [a, b] = status.ant_snr_db ?? [];
    updateSignalMeter('hudA', Number.isFinite(a) && a > -99 ? a : status.snr_db);
    updateSignalMeter('hudB', b);
  }
  detectedAspect = (status.aspect ?? status.video?.aspect) === '4:3' ? '4:3' : '16:9';
  applyVideoAspect();
  paintOsd();
});
setInterval(() => {
  if (!connected) return;
  renderIq();
  if (busy || scan || usbTest || watchStartedAt === null) return;
  const now = performance.now();
  const silentFor = now - Math.max(watchStartedAt, lastBankAt);
  if (silentFor >= 1200 && locked) setLock(false);
  // The native receiver already restarts the stream and can fall back to 20 MS/s.
  // A page timeout during that transition must not close its USB handle.
  if (nativeRx) return;
  if (silentFor < STALL_MS || now - lastRecoveryAt < RETRY_COOLDOWN_MS) return;
  if (retries < 2) void recoverStream('no fresh I/Q');
  else message('I/Q не восстановился после двух попыток. Нажмите «Стоп» и подключите USB снова.');
}, 250);
radio.on('osd', event => { osdState = event; paintOsd(); });
worker.addEventListener('error', () => message('Не удалось загрузить браузерный приёмник'));
radio.on('fatal', text => { ready = false; connected = false; unlockUsb(); renderConnection(); message(text); });
navigator.usb?.addEventListener('disconnect', event => {
  if (!isAdapter(event.device)) return;
  void probe();
  if (connected && !switching) void stop();
});
navigator.usb?.addEventListener('connect', event => { if (isAdapter(event.device)) void probe(); });

byId('band').onchange = () => {
  const current = mode();
  current.band = byId('band').value;
  select(current.bands[current.band][1][0]).catch(e => message(e.message));
};
byId('signal').onchange = () => {
  byId('scanPanel').hidden = true;
  byId('scanResults').replaceChildren();
  renderBands();
  updatePictureQuality();
  select(mode().channel).catch(e => message(e.message));
};
byId('pictureQuality').onchange = updatePictureQuality;
byId('fmWidth').onchange = async () => {
  const width = byId('fmWidth').value;
  if (width === fmWidth || recorder || usbTest || scan) return;
  await stop();
  if (width === 'wide') profile.searchParams.set('fm', 'wide');
  else profile.searchParams.delete('fm');
  location.assign(profile.href);
};
byId('analogRate').onchange = byId('diversity').onchange = byId('comb').onchange = () => {
  select(mode().channel).catch(error => message(error.message));
};
offsetTuning.onchange = () => {
  localStorage.setItem('phonevisual.offsetTuning', offsetTuning.checked ? 'on' : 'off');
  select(mode().channel).catch(error => message(error.message));
};
byId('connect').onclick = () => void connect();
byId('stop').onclick = () => void stop();
byId('scan').onclick = () => startScan().catch(error => message(error.message));
byId('exit').onclick = async () => {
  if (recorder) return;
  await stop();
  try {
    const response = await fetch('/api/shutdown', { method: 'POST' });
    if (!response.ok) throw new Error('HTTP ' + response.status);
    window.close();
    message('PhoneVisual stopped');
    byId('connect').disabled = true;
  } catch (error) { message(error.message); }
};
byId('copyRx').onclick = async () => {
  const hardware = byId('hardware').textContent;
  const rx = byId('rxDetails');
  const snapshot = rx.hidden ? hardware : hardware + '\n' + rx.textContent;
  try {
    await navigator.clipboard.writeText(snapshot);
    message('RX скопирован');
  } catch (error) {
    message('Clipboard: ' + error.message);
  }
};
byId('usbTest').onclick = () => void startUsbTest();
byId('refresh').onclick = () => void probe();
byId('showOsd').onchange = paintOsd;
byId('fullscreen').hidden = !screen.requestFullscreen;
byId('fullscreen').onclick = () => (document.fullscreenElement ? document.exitFullscreen() : byId('screen').requestFullscreen())
  .catch(error => message(error.message));
byId('record').onclick = () => { try { capture(); } catch (error) { byId('recordState').textContent = error.message; } };
restoreChannel();
updatePictureQuality();
renderBands();
dial();
void probe();
loadFont().catch(e => message('OSD: ' + e.message));
radio.ready().then(() => {
  ready = true;
  renderConnection();
  message(nativeRx || navigator.usb ? 'Приёмник готов к подключению' : 'Откройте приложение в Microsoft Edge или Chrome с WebUSB');
}).catch(error => message(error.message));



const desktopHost = globalThis.chrome?.webview;
const prepareUsb = byId('prepareUsb');
if (desktopHost && prepareUsb) {
  prepareUsb.hidden = false;
  prepareUsb.onclick = async () => {
    if (busy || recorder || usbTest || scan) return;
    if (connected) await stop();
    prepareUsb.disabled = true;
    desktopHost.postMessage('prepare-winusb');
  };
  desktopHost.addEventListener('message', event => {
    if (event.data !== 'refresh-usb') return;
    prepareUsb.disabled = false;
    void probe();
  });
}
