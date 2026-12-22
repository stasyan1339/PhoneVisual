const get = id => document.getElementById(id);
const connect = get('raceConnect');
const controls = get('raceControls');
const type = get('raceType');
const duration = get('raceDuration');
const limit = get('raceLimit');
const pilotSelect = get('raceSelect');
const sound = get('raceSound');
const status = get('raceStatus');
const message = get('raceCommand');
const formats = new Map(Array.from(type.options, option => [Number(option.value), option.textContent]));
let session, audio;
sound.checked = localStorage.getItem('phonevisual.raceSound') !== 'off';

function enableAudio() {
  if (!sound.checked) return;
  try {
    audio ??= new AudioContext();
    void audio.resume().catch(() => {});
  } catch { /* The race controls also work without audio. */ }
}

function tone(long) {
  if (!sound.checked || audio?.state !== 'running') return;
  const start = audio.currentTime;
  const end = start + (long ? .95 : 1.1);
  const oscillator = audio.createOscillator(), gain = audio.createGain();
  oscillator.type = 'triangle';
  oscillator.frequency.value = long ? 880 : 440;
  gain.gain.setValueAtTime(.14, start);
  gain.gain.setValueAtTime(.14, start + (long ? .7 : .1));
  gain.gain.exponentialRampToValueAtTime(.0001, end);
  oscillator.connect(gain).connect(audio.destination);
  oscillator.start(start);
  oscillator.stop(end);
}

const limitMode = value => [2,3].includes(Number(value));
const timed = race => !limitMode(race.format);
const remaining = race => Math.max(0, Math.ceil((race.duration - race.elapsed) / 1000));
const clock = seconds => Math.floor(seconds / 60) + ':' + String(seconds % 60).padStart(2, '0');
const time = ms => ms > 0 ? (ms / 1000).toFixed(3) + ' с' : '—';
const name = pilot => pilot.name || 'Пилот ' + (Number(pilot.slot) + 1);

async function request(path, current, body) {
  const response = await fetch('/api/zasechka/' + path, {
    method: body === undefined ? 'GET' : 'POST',
    headers: body === undefined ? {'X-PhoneVisual': '1'} : {'X-PhoneVisual': '1', 'Content-Type': 'application/json'},
    signal: AbortSignal.any([current.abort.signal, AbortSignal.timeout(3200)]),
    body: body === undefined ? undefined : JSON.stringify(body),
    cache: 'no-store'
  });
  if (!response.ok) throw new Error(response.status === 400 ? (await response.text()).trim() : 'unavailable');
  return response.json();
}

function controlsState() {
  const current = session;
  const ready = !!current?.race && !current.busy;
  const ongoing = current?.race?.state === 1;
  get('raceStart').disabled = !ready || ongoing || !current.race.pilots.length;
  get('raceStop').disabled = !ready || !ongoing;
  type.disabled = duration.disabled = limit.disabled = get('raceSave').disabled = !ready || ongoing || !current.config;
  get('raceLimitRow').hidden = !limitMode(type.value);
}

function showConfig(config) {
  type.value = formats.has(Number(config.formatMode)) ? config.formatMode : config.limit > 0 ? '3' : '1';
  duration.value = config.duration / 1000;
  duration.min = Math.max(1, (config.minimum || 0) / 1000);
  limit.value = config.limit || 3;
}

function overlay(race, pilot, row) {
  const view = get('raceOverlay');
  view.hidden = !race || !pilot;
  if (view.hidden) return;
  const write = (id, value) => { get(id).textContent = value; };
  write('racePilot', name(pilot) + ' · ' + pilot.freq + ' МГц');
  write('raceClock', race.waiting ? 'Ожидание старта' : race.state === 2 ? 'Финиш' : race.state === 0 ? 'До старта' :
    clock(timed(race) ? remaining(race) : Math.floor(race.elapsed / 1000)));
  write('raceFormat', formats.get(race.format) || '—');
  write('raceMetricLabel', 'Круги');
  write('raceMetric', pilot.laps.length + (timed(race) ? '' : ' / ' + race.limit));
  write('raceLast', time(pilot.laps.at(-1)));
  write('raceBest', time(row.best));
  const lead = race.pilots.map(p => {
    const laps = timed(race) ? p.laps : p.laps.slice(0, race.limit);
    return {p, count: laps.length, score: [2,4].includes(race.format) ? Math.min(...laps) : laps.reduce((a,b) => a+b, 0)};
  }).filter(x => timed(race) ? x.count > 0 : x.count === race.limit)
    .sort((a,b) => (race.format === 1 ? b.count-a.count : 0) || a.score-b.score)[0];
  write('raceLeader', lead ? 'Лидер · ' + name(lead.p) : 'Пока без результата');
}

function showRace(current, tune = false) {
  const race = current.race;
  const key = JSON.stringify(race.pilots.map(({slot, name, freq}) => [slot, name, freq]));
  if (pilotSelect.dataset.pilots !== key) {
    const before = pilotSelect.value;
    pilotSelect.replaceChildren(...race.pilots.map(p => new Option(name(p) + ' · ' + p.freq + ' МГц', p.slot)));
    if (race.pilots.some(p => String(p.slot) === before)) pilotSelect.value = before;
    pilotSelect.disabled = !race.pilots.length;
    pilotSelect.dataset.pilots = key;
    tune = true;
  }
  const pilot = race.pilots.find(p => String(p.slot) === pilotSelect.value);
  const list = get('racePilots');
  list.replaceChildren(...race.pilots.map(p => {
    const row = document.createElement('li');
    row.textContent = name(p) + ' · ' + p.laps.length + ' кр. · лучший ' + time(p.laps.length ? Math.min(...p.laps) : 0);
    return row;
  }));
  list.hidden = !race.pilots.length;
  overlay(race, pilot, {best: pilot?.laps.length ? Math.min(...pilot.laps) : 0});
  if (pilot) {
    if (tune) window.dispatchEvent(new CustomEvent('picture:pilot', {detail: pilot}));
    window.dispatchEvent(new CustomEvent('picture:lap', {detail: {
      pilot, race: race.id, format: race.format, state: race.waiting ? 0 : race.state, sampledAt: race.sampledAt
    }}));
  }
  controlsState();
}

async function poll(current) {
  try {
    if (current.busy) return;
    if (!current.config) {
      current.config = await request('config', current);
      if (session !== current) return;
      showConfig(current.config);
    }
    const before = performance.timeOrigin + performance.now();
    const race = await request('picture', current);
    race.sampledAt = (before + performance.timeOrigin + performance.now()) / 2;
    if (session !== current || current.busy) return;
    if (!Array.isArray(race.pilots) || !race.pilots.every(p => Array.isArray(p.laps))) throw new Error('invalid picture');
    const previous = current.race;
    current.race = race;
    let count = 0;
    if (race.waiting && sound.checked) {
      const live = await request('live', current).catch(() => null);
      if (live?.id === race.id && live.waitingForStart) count = live.countdown;
    }
    if (session !== current || current.busy) return;
    if (previous) {
      const started = race.state === 1 && !race.waiting && (previous.id !== race.id || previous.waiting || previous.state !== 1);
      const ended = race.state === 2 && previous.id === race.id && previous.state === 1;
      const startTick = count >= 1 && count <= 3 && current.count !== count;
      const endTick = race.state === 1 && !race.waiting && timed(race) && remaining(race) >= 1 &&
        remaining(race) <= 3 && remaining(previous) !== remaining(race);
      if (started || ended || startTick || endTick) tone(started || ended);
    }
    current.count = count;
    status.textContent = race.waiting ? 'Ожидание старта' : race.state === 1 ? 'Гонка идёт' : 'Засечка подключена';
    showRace(current);
  } catch {
    if (session !== current) return;
    current.race = null;
    status.textContent = 'Засечка недоступна. Проверьте Wi-Fi контроллера.';
    get('racePilots').hidden = true;
    overlay();
    controlsState();
  } finally {
    if (session === current) current.timer = setTimeout(() => void poll(current), 400);
  }
}

async function command(task) {
  const current = session;
  if (!current?.race || current.busy) return;
  current.busy = true;
  controlsState();
  message.textContent = 'Отправляем команду…';
  try {
    const result = await task(current);
    if (session === current) message.textContent = result;
  } catch (error) {
    if (session === current) message.textContent = ({
      busy: 'Засечка занята', receiver: 'C5 не передаёт данные по каналам пилотов',
      'no-pilots': 'Добавьте активных пилотов на контроллере',
      'below-minimum': 'Длительность меньше минимального времени круга'
    })[error.message] || 'Засечка не подтвердила команду';
  } finally {
    current.busy = false;
    controlsState();
  }
}

connect.onclick = () => {
  if (session) {
    session.abort.abort();
    clearTimeout(session.timer);
    session = undefined;
    if (get('autoDvr').checked) {
      get('autoDvr').checked = false;
      get('autoDvr').dispatchEvent(new Event('change'));
    }
    controls.hidden = true;
    overlay();
    status.textContent = 'Не подключена';
    connect.textContent = 'Подключить';
    return;
  }
  enableAudio();
  session = {abort: new AbortController()};
  controls.hidden = false;
  message.textContent = '';
  status.textContent = 'Подключение…';
  connect.textContent = 'Отключить';
  controlsState();
  void poll(session);
};
pilotSelect.onchange = () => { if (session?.race) showRace(session, true); };
type.onchange = controlsState;
sound.onchange = () => {
  localStorage.setItem('phonevisual.raceSound', sound.checked ? 'on' : 'off');
  enableAudio();
};
get('raceStart').onclick = () => {
  enableAudio();
  void command(async current => {
    await request('race', current, {action:'start', date: Math.floor(Date.now()/1000)});
    return 'Команда старта принята';
  });
};
get('raceStop').onclick = () => void command(async current => {
  await request('race', current, {action:'stop'});
  return 'Гонка остановлена';
});
get('raceSave').onclick = () => void command(async current => {
  const settings = await request('config', current);
  const formatMode = Number(type.value);
  const durationMs = Math.round(Number(duration.value)*1000);
  const limitValue = limitMode(formatMode) ? Number(limit.value) : 0;
  if (!formats.has(formatMode) || !(durationMs >= 1000 && durationMs <= 3600000) ||
      (limitMode(formatMode) && (!Number.isInteger(limitValue) || limitValue < 1 || limitValue > 128)))
    return 'Укажите время от 1 до 3600 секунд и от 1 до 128 кругов';
  if (durationMs < settings.minimum) throw new Error('below-minimum');
  current.config = await request('config', current, {...settings, formatMode, duration: durationMs, limit: limitValue});
  if (session === current) showConfig(current.config);
  return 'Настройки сохранены';
});
