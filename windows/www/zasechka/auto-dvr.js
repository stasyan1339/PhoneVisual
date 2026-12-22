export function fastestSeries(laps, length, count, finish, best = Infinity) {
  let candidate;
  let end = finish;
  for (let last = laps.length - 1; last >= Math.max(count, length - 1); last--) {
    const first = last - length + 1;
    const ms = laps.slice(first, last + 1).reduce((sum, lap) => sum + lap, 0);
    if (ms < (candidate?.ms ?? best)) candidate = {first, last, ms, from:end - ms, to:end};
    end -= laps[last];
  }
  return candidate;
}

export function setupAutoDvr(radio, picture) {
  const toggle = document.getElementById('autoDvr');
  const folderButton = document.getElementById('autoDvrFolder');
  const link = document.getElementById('autoDvrLast');
  const status = document.getElementById('autoDvrStatus');
  const series = document.getElementById('autoDvrSeries');
  const seriesCount = document.getElementById('autoDvrCount');
  const report = document.getElementById('autoDvrReport');
  const summary = document.getElementById('autoDvrSummary');
  const lapsList = document.getElementById('autoDvrLaps');
  const outcome = document.getElementById('autoDvrOutcome');
  const fileLabel = document.getElementById('autoDvrFile');
  let folder, url, timer, tracker, channel, job, reportKey, downloadName, lastSample = -Infinity;
  folderButton.hidden = !window.showDirectoryPicker;

  folderButton.onclick = async () => {
    try {
      folder = await window.showDirectoryPicker({mode:'readwrite'});
      status.textContent = 'После финиша клип сохранится в «' + folder.name + '».';
    } catch (error) {
      if (error.name !== 'AbortError') status.textContent = 'Не удалось открыть папку DVR.';
    }
  };

  function showReport(pilot, candidate, message, filename = '') {
    report.hidden = false;
    const name = pilot.name || 'Пилот ' + (pilot.slot + 1);
    const range = candidate?.first === candidate?.last ? 'круг ' + (candidate?.first + 1)
      : 'круги ' + (candidate?.first + 1) + '–' + (candidate?.last + 1);
    summary.textContent = candidate
      ? name + ' · ' + range + ' · ' + (candidate.ms / 1000).toFixed(3) + ' с'
      : name + ' · завершено кругов: ' + pilot.laps.length;
    const rows = candidate ? pilot.laps.slice(candidate.first, candidate.last + 1) : [];
    lapsList.replaceChildren(...rows.map((ms, index) => {
      const row = document.createElement('li');
      row.textContent = 'Круг ' + (candidate.first + index + 1) + ' · ' + (ms / 1000).toFixed(3) + ' с';
      return row;
    }));
    fileLabel.hidden = !filename;
    fileLabel.textContent = filename ? 'Файл: ' + filename : '';
    outcome.textContent = message;
  }

  function showFinish(pilot, key, length) {
    if (job?.key === key) {
      job.finished = true;
      if (job.clip) void publishClip(job);
      else if (job.pending) outcome.textContent = 'Финиш. Нарезаем лучший клип…';
      return;
    }
    if (reportKey === key) return;
    reportKey = key;
    job = undefined;
    const candidate = fastestSeries(pilot.laps, length, 0, 0);
    const message = !toggle.checked ? 'Клип не создан: авто-DVR было выключено.'
      : !candidate ? 'Клип не создан: для серии нужно кругов подряд: ' + length + '.'
      : !Number.isFinite(pilot.gateAge) ? 'Клип не создан: обновите дев-прошивку C3.'
      : 'Клип не создан: лучшая серия уже завершилась к началу записи или видео не попало в буфер.';
    showReport(pilot, candidate, message);
  }

  function updateOverlay() {
    const current = picture();
    radio.post({t:'lap-overlay', overlay: performance.now() - lastSample < 1500 && current.locked && current.overlay.race &&
      current.frequency === channel?.frequency && current.signal === channel.signal ? current.overlay : null});
  }

  toggle.onchange = () => {
    tracker = channel = undefined;
    lastSample = -Infinity;
    clearInterval(timer);
    radio.post({t:'lap-enable', enabled: toggle.checked});
    if (toggle.checked) {
      timer = setInterval(updateOverlay, 200);
      status.textContent = 'Авто-DVR включён. Подключите засечку и выберите пилота.';
    } else {
      status.textContent = 'Авто-DVR выключен.';
      if (job && !job.finished) {
        outcome.textContent = 'Сохранение отменено: авто-DVR выключено до финиша.';
        job.pending = false;
        job.clip = null;
      }
    }
  };

  window.addEventListener('picture:lap', ({detail: {pilot, race, format, state, sampledAt}}) => {
    series.hidden = format !== 1;
    const length = format === 1 ? Number(seriesCount.value) : 1;
    const signal = Number(pilot.band) >= 14 ? '1' : '0';
    const key = [race, pilot.slot, pilot.freq, signal, length].join(':');
    if (!toggle.checked) {
      if (state === 2) showFinish(pilot, key, length);
      return;
    }
    lastSample = performance.now();
    if (!channel || channel.slot !== pilot.slot || channel.frequency !== pilot.freq || channel.signal !== signal) {
      channel = {slot:pilot.slot, frequency:pilot.freq, signal};
      radio.post({t:'lap-reset'});
      status.textContent = 'Буфер DVR · ' + (pilot.name || 'Пилот ' + (pilot.slot + 1)) + ' · ' + pilot.freq + ' МГц';
    }
    updateOverlay();

    if (tracker?.key !== key) {
      // Ignore laps already completed when first selecting an ongoing session.
      tracker = {key, count:pilot.laps.length, best:fastestSeries(pilot.laps, length, 0, 0)?.ms ?? Infinity};
      if (state === 2) showFinish(pilot, key, length);
      return;
    }
    if (!state || pilot.laps.length <= tracker.count) {
      if (state === 2) showFinish(pilot, key, length);
      return;
    }
    if (!Number.isFinite(pilot.gateAge)) {
      status.textContent = 'Для точной нарезки обновите дев-прошивку C3.';
      if (state === 2) showFinish(pilot, key, length);
      return;
    }
    const candidate = fastestSeries(pilot.laps, length, tracker.count,
      sampledAt - pilot.gateAge, tracker.best);
    tracker.count = pilot.laps.length;
    if (!candidate) {
      if (state === 2) showFinish(pilot, key, length);
      return;
    }
    tracker.best = candidate.ms;
    const safeName = (pilot.name || 'Pilot-' + (pilot.slot + 1))
      .replace(/[<>:"/\\|?*\p{Cc}]/gu, '_').trim().slice(0, 60) || 'Pilot';
    const stamp = new Date(candidate.to).toISOString().replaceAll(':','-');
    const range = length === 1 ? 'L' + (candidate.last + 1) : 'L' + (candidate.first + 1) + '-' + (candidate.last + 1);
    const filename = safeName + '_' + pilot.freq + 'MHz_' + range + '_' + (candidate.ms / 1000).toFixed(3) + 's_' + stamp + '.webm';
    status.textContent = length === 1 ? 'Лучший круг №' + (candidate.last + 1)
      : 'Лучшая серия: круги ' + (candidate.first + 1) + '–' + (candidate.last + 1);
    reportKey = key;
    job = {key, filename, pending:true, finished:state === 2, published:false};
    showReport(pilot, candidate, state === 2 ? 'Финиш. Нарезаем лучший клип…' : 'Готовим клип к финишу…', filename);
    radio.post({t:'lap-save', from:candidate.from, to:candidate.to, filename});
  });

  radio.on('auto-dvr', async event => {
    if (event.error) {
      toggle.checked = false;
      clearInterval(timer);
      status.textContent = event.error;
      if (job?.pending) {
        outcome.textContent = 'Клип не создан: ' + event.error;
        job.pending = false;
      }
      return;
    }
    if (!job?.pending || event.filename !== job.filename) return;
    const currentJob = job;
    if (event.notice) {
      status.textContent = outcome.textContent = event.notice;
      currentJob.pending = false;
      return;
    }
    if (!event.file) return;

    currentJob.pending = false;
    currentJob.clip = event;
    if (currentJob.finished) await publishClip(currentJob);
    else status.textContent = outcome.textContent = 'Лучший клип готов. Сохранится после финиша.';
  });

  async function publishClip(currentJob) {
    if (currentJob.published) return;
    currentJob.published = true;
    const event = currentJob.clip;
    currentJob.clip = null;
    if (url) URL.revokeObjectURL(url);
    url = URL.createObjectURL(event.file);
    downloadName = event.filename;
    link.href = url;
    link.download = downloadName;
    link.textContent = 'Скачать ' + downloadName;
    link.hidden = false;
    const fileSize = (event.file.size / (1024 * 1024)).toFixed(2) + ' МиБ';
    const details = Number.isFinite(event.fps) ? fileSize + ' · ' + event.fps.toFixed(1) + ' кадр/с' : fileSize;
    const target = folder;
    if (target) {
      try {
        const handle = await target.getFileHandle(event.filename,{create:true});
        const file = await handle.createWritable();
        await file.write(event.file);
        await file.close();
        if (job === currentJob) status.textContent = outcome.textContent =
          'Сохранено в «' + target.name + '» · ' + details;
        return;
      } catch {
        if (folder === target) folder = undefined;
      }
    }
    if (job !== currentJob || downloadName !== event.filename) return;
    link.click();
    status.textContent = outcome.textContent = (target ? 'Запись в выбранную папку не удалась. ' : '') +
      'Клип готов · ' + details + '. Загрузка передана браузеру.';
  }
}
