const byId = id => document.getElementById(id);
const overlay = byId('raceOverlay');
const pilotSelect = byId('raceSelect');
const connect = byId('raceConnect');
const status = byId('raceStatus');
const demo = byId('raceDemo');
const formats = {
  1: 'Больше кругов за время',
  2: 'Лучший круг за заданное число кругов',
  3: 'Сумма времени заданного числа кругов',
  4: 'Лучший круг за время',
};
const fixture = {
  id: 1, format: 1, limit: 3, duration: 90000, elapsed: 36200, state: 1,
  pilots: [{slot: 0, name: 'Пилот 1', freq: 5658, laps: [12450, 11920]},
    {slot: 1, name: 'Пилот 2', freq: 5732, laps: [12800, 12730]}],
};
const seconds = ms => ms > 0 ? (ms / 1000).toFixed(3) + ' с' : '—';
const clock = ms => {
  const count = Math.ceil(Math.max(0, ms) / 1000);
  return Math.floor(count / 60) + ':' + String(count % 60).padStart(2, '0');
};
const pilotName = pilot => pilot.name || 'Пилот ' + (pilot.slot + 1);
const timeMode = format => format === 1 || format === 4;
const bestMode = format => format === 2 || format === 4;
const preferredPilot = new URL(location.href).searchParams.get('pilot');
let latest;
let appliedPreferred = false;
let pollRun = 0;
let polling = false;
let demoMode = false;
let fullscreenFallback = false;

function setView(receiver) {
  byId('pictureLayout').classList.toggle('receiver-view', receiver);
  byId('receiverPanel').hidden = !receiver;
  byId('showReceiver').setAttribute('aria-pressed', String(receiver));
  byId('showPicture').setAttribute('aria-pressed', String(!receiver));
}
byId('showReceiver').onclick = () => setView(true);
byId('showPicture').onclick = () => setView(false);
setView(true);

function result(pilot, race) {
  const timed = timeMode(race.format);
  const laps = timed ? pilot.laps : pilot.laps.slice(0, race.limit);
  const total = laps.reduce((sum, lap) => sum + lap, 0);
  const best = laps.length ? Math.min(...laps) : 0;
  return {pilot, laps, total, best, last: laps.at(-1), complete: laps.length > 0 &&
    (timed || laps.length === race.limit), score: bestMode(race.format) ? best : total};
}

function render() {
  const race = latest;
  if (!race) {
    overlay.hidden = true;
    return;
  }
  const timed = timeMode(race.format);
  const pilots = race.pilots.map(pilot => result(pilot, race));
  const selected = pilots.find(row => String(row.pilot.slot) === pilotSelect.value);
  const leader = pilots.filter(row => row.complete).sort((a, b) =>
    (race.format === 1 ? b.laps.length - a.laps.length : 0) || a.score - b.score)[0];
  const target = timed ? clock(race.duration) : race.limit + ' кр.';
  byId('raceFormat').textContent = formats[race.format] + ' · ' + target;
  byId('racePilot').textContent = selected ? pilotName(selected.pilot) + ' · ' + selected.pilot.freq + ' МГц' : 'Пилот не выбран';
  byId('raceClock').textContent = demoMode ? 'Демо' : race.state === 2 ? 'Финиш' : race.waiting ? 'Ожидание старта'
    : race.state === 0 ? 'До старта' : timed ? clock(race.duration - race.elapsed) : clock(race.elapsed);
  byId('raceMetricLabel').textContent = race.format === 3 ? 'Сумма кругов' : 'Круги';
  byId('raceMetric').textContent = selected ? race.format === 3 ? seconds(selected.total)
    : selected.laps.length + (timed ? '' : ' / ' + race.limit) : '—';
  byId('raceLast').textContent = seconds(selected?.last);
  byId('raceBest').textContent = seconds(selected?.best);
  const leadScore = leader && (race.format === 1 ? leader.laps.length + ' кр. · ' + seconds(leader.total) : seconds(leader.score));
  byId('raceLeader').textContent = leader ? 'Лидер · ' + pilotName(leader.pilot) + ' · ' + leadScore : 'Пока без результата';
  overlay.hidden = false;
}

function syncPilot() {
  if (!latest || demoMode) return;
  const pilot = latest.pilots.find(item => String(item.slot) === pilotSelect.value);
  const indicator = byId('syncStatus');
  indicator.hidden = !pilot;
  if (!pilot) return;
  window.dispatchEvent(new CustomEvent('picture:pilot', {detail: pilot}));
  if (latest.receivedAt) window.dispatchEvent(new CustomEvent('picture:lap', {
    detail: {pilot, race: latest.id, format: latest.format, state: latest.state, sampledAt: latest.receivedAt},
  }));
}

function applyRace(race) {
  const before = pilotSelect.value;
  const signature = JSON.stringify(race.pilots.map(({slot, name, freq}) => [slot, name, freq]));
  if (pilotSelect.dataset.pilots !== signature) {
    pilotSelect.replaceChildren(...race.pilots.map(pilot =>
      new Option(pilotName(pilot) + ' · ' + pilot.freq + ' МГц', pilot.slot)));
    const candidate = !appliedPreferred && !demoMode && preferredPilot !== null ? preferredPilot : before;
    if (race.pilots.some(pilot => String(pilot.slot) === candidate)) pilotSelect.value = candidate;
    if (!demoMode && race.pilots.length) appliedPreferred = true;
    pilotSelect.disabled = !race.pilots.length;
    pilotSelect.dataset.pilots = signature;
  }
  latest = race;
  render();
  syncPilot();
}
pilotSelect.onchange = () => {
  render();
  syncPilot();
};

async function poll(run) {
  try {
    const sentAt = performance.timeOrigin + performance.now();
    const response = await fetch('/api/zasechka/picture', {
      headers: {'X-PhoneVisual': '1'}, credentials: 'omit', signal: AbortSignal.timeout(3000),
    });
    if (!response.ok) throw new Error('HTTP ' + response.status);
    const receivedAt = performance.timeOrigin + performance.now();
    const race = await response.json();
    race.receivedAt = (sentAt + receivedAt) / 2;
    if (run !== pollRun) return;
    applyRace(race);
    status.textContent = 'Засечка подключена. Канал берётся из настроек выбранного пилота.';
  } catch {
    if (run !== pollRun) return;
    latest = null;
    byId('syncStatus').hidden = true;
    render();
    status.textContent = 'Нет связи с засечкой. Проверьте Wi‑Fi C3, дев‑прошивку и доступ к локальной сети.';
  }
  if (run === pollRun) setTimeout(() => poll(run), 400);
}

function stopPolling() {
  ++pollRun;
  polling = false;
  connect.textContent = 'Подключить засечку';
  byId('syncStatus').hidden = true;
}
connect.onclick = () => {
  if (polling) {
    stopPolling();
    latest = null;
    status.textContent = 'Засечка отключена.';
    render();
    return;
  }
  demoMode = false;
  latest = null;
  render();
  polling = true;
  connect.textContent = 'Отключить засечку';
  status.textContent = 'Подключаемся к засечке…';
  void poll(++pollRun);
};
demo.onclick = () => {
  stopPolling();
  demoMode = true;
  status.textContent = 'Демонстрационные результаты.';
  applyRace(fixture);
};

const screen = byId('screen');
const fullscreen = byId('fullscreen');
byId('exitPicture').onclick = async () => {
  if (document.fullscreenElement) await document.exitFullscreen();
  fullscreenFallback = false;
  screen.classList.remove('screen-expanded');
};
fullscreen.addEventListener('click', async event => {
  event.stopImmediatePropagation();
  if (fullscreenFallback || document.fullscreenElement) return byId('exitPicture').click();
  try {
    await screen.requestFullscreen();
  } catch {
    fullscreenFallback = true;
    screen.classList.add('screen-expanded');
  }
}, true);
document.addEventListener('keydown', event => {
  if (event.key === 'Escape' && fullscreenFallback) byId('exitPicture').click();
});
window.addEventListener('load', () => { fullscreen.hidden = false; });
