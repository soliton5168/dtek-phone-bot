// Выполняется внутри страницы https://www.dtek-dnem.com.ua/ua/shutdowns (WebView приложения).
// Читает объявления, отключение по адресу и графики очередей, формирует текст для Telegram
// и возвращает его в приложение через DtekBridge.onResult(json).
(function () {
  const URL = 'https://www.dtek-dnem.com.ua/ua/shutdowns';

  const esc = s => String(s == null ? '' : s)
    .replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;');
  const clean = s => (s || '').replace(/ /g, ' ').split('\n')
    .map(l => l.replace(/\s+/g, ' ').trim()).filter(Boolean).join('\n');
  const htmlText = h => esc((h || '').replace(/<br\s*\/?>/gi, '\n').replace(/<[^>]+>/g, '')
    .replace(/&nbsp;/g, ' ').trim());
  // Апострофы и регистр пишут по-разному: «Пов'язане», «Пов’язане», «Повʼязане» — считаем одинаковыми.
  const norm = s => String(s || '').toLowerCase().replace(/['’ʼ`]/g, "'").replace(/\s+/g, ' ').trim();
  const findKey = (keys, want) => {
    const w = norm(want);
    return keys.find(k => k === want) || keys.find(k => norm(k) === w) || null;
  };

  function done(obj) { DtekBridge.onResult(JSON.stringify(obj)); }

  async function waitReady() {
    for (let i = 0; i < 60; i++) {
      if (typeof DisconSchedule === 'object' && DisconSchedule.fact && typeof $ === 'function'
          && DisconSchedule.ajax && DisconSchedule.ajax.url) return true;
      await new Promise(r => setTimeout(r, 1000));
    }
    return false;
  }

  // ---------- интервалы ----------
  function intervals(hours) {
    const off = {no: [1, 1], first: [1, 0], second: [0, 1]};
    const maybe = {maybe: [1, 1], mfirst: [1, 0], msecond: [0, 1]};
    const so = [], sm = [];
    for (let h = 1; h <= 24; h++) {
      const s = (hours || {})[String(h)] || 'yes';
      so.push(...(off[s] || [0, 0])); sm.push(...(maybe[s] || [0, 0]));
    }
    const pad = n => String(n).padStart(2, '0');
    const t = i => pad(Math.floor(i / 2)) + ':' + (i % 2 ? '30' : '00');
    const ranges = slots => {
      const out = []; let start = null;
      [...slots, 0].forEach((v, i) => {
        if (v && start === null) start = i;
        else if (!v && start !== null) { out.push(t(start) + '–' + t(i)); start = null; }
      });
      return out;
    };
    return [ranges(so), ranges(sm)];
  }

  function fmtDay(hours) {
    const [off, maybe] = intervals(hours);
    const lines = [];
    if (off.length) lines.push('🔴 Без света: ' + off.join(', '));
    if (maybe.length) lines.push('🟡 Возможно: ' + maybe.join(', '));
    return lines.join('\n') || '🟢 Отключений нет';
  }

  function dayLabel(ts) {
    const d = new Date(Number(ts) * 1000);
    const wd = ['вс', 'пн', 'вт', 'ср', 'чт', 'пт', 'сб'][d.getDay()];
    return String(d.getDate()).padStart(2, '0') + '.' + String(d.getMonth() + 1).padStart(2, '0') + ' (' + wd + ')';
  }

  // ---------- текст ----------
  function fmtOutage(o, msgs, upd) {
    let t;
    if (o.cek) {
      t = 'ℹ️ Адрес подключён к ЦЕК — график уточняйте у ОСББ/ЖЕК.';
    } else if (!(o.sub_type || o.start_date || o.end_date)) {
      t = '🟢 Сейчас отключение по вашему адресу не зафиксировано.';
      const extra = [htmlText(msgs['no-blackout'])];
      if (o.voluntarily) extra.push(htmlText(msgs['under-discon']));
      extra.push(htmlText(msgs['extra-message']));
      const e = extra.filter(Boolean);
      if (e.length) t += '\n<i>' + e.join('\n') + '</i>';
    } else {
      const reason = o.type === '1' ? 'планові ремонтні роботи' : (o.sub_type || '—');
      t = '⚡️ <b>По вашему адресу нет света</b>\nПричина: ' + esc(reason) +
          '\nНачало: ' + esc(o.start_date || '—') +
          '\nОриентировочное восстановление: ' + esc(o.end_date || '—');
      if ((o.sub_type || '').includes('Екстренні')) t += '\n<i>Графики стабилизационных отключений не действуют.</i>';
      if (o.voluntarily) t += '\n<i>Для графика по адресу обращайтесь в ОСББ/ЖЕК.</i>';
    }
    if (upd) t += '\n\nДата оновлення інформації – ' + esc(upd);
    return t;
  }

  async function run(cfg) {
    if (!(await waitReady())) return done({ok: false, error: 'Страница ДТЕК не загрузилась'});

    const notices = [];
    document.querySelectorAll('#modal-attention .modal__container, .m-attention .modal__container').forEach(el => {
      const t = clean(el.innerText || el.textContent);
      if (t && !notices.includes(t)) notices.push(t);
    });
    const msgs = DisconSchedule.messages instanceof Map ? Object.fromEntries(DisconSchedule.messages)
      : (DisconSchedule.messages || {});

    let fact = DisconSchedule.fact, preset = DisconSchedule.preset;
    let problem = null, outage = null, siteGroups = [], upd = null;
    const cities = Object.keys(DisconSchedule.streets || {});
    // Один и тот же город бывает записан несколько раз (разные апострофы) — берём тот, где есть улица.
    const cands = cities.filter(k => norm(k) === norm(cfg.city));
    const city = cands.find(k => findKey(DisconSchedule.streets[k] || [], cfg.street)) || cands[0] || null;
    if (!city) {
      problem = 'Населённый пункт «' + cfg.city + '» не найден на сайте';
    } else {
      const street = findKey(DisconSchedule.streets[city] || [], cfg.street);
      if (!street) {
        problem = 'Улица «' + cfg.street + '» не найдена в «' + city + '»';
      } else {
        const data = [{name: 'city', value: city}, {name: 'street', value: street},
                      {name: 'updateFact', value: fact.update || ''}];
        const a = await new Promise(r => $.post(DisconSchedule.ajax.url, {method: 'getHomeNum', data}, r, 'JSON')
          .fail(x => r({result: false, err: x.status})));
        if (!a || !a.result) {
          problem = 'Сайт не ответил на запрос по адресу';
        } else {
          if (a.fact) { fact = a.fact; preset = a.preset || preset; }
          upd = a.updateTimestamp;
          const houses = a.data || {};
          const hk = findKey(Object.keys(houses), String(cfg.house)) ||
                     (houses['-'] ? '-' : null);
          if (!hk) {
            problem = 'Дом «' + cfg.house + '» не найден на улице «' + street + '»';
          } else {
            const h = houses[hk];
            siteGroups = h.sub_type_reason || [];
            outage = {type: h.type || '', sub_type: h.sub_type || '', start_date: h.start_date || '',
                      end_date: h.end_date || '', voluntarily: !!h.voluntarily, cek: !!h.cek};
          }
        }
      }
    }

    // Только очереди, которые сайт указывает для этого адреса.
    const groups = siteGroups;
    const names = (preset && preset.sch_names) || {};
    const label = g => esc(names[g] || g);
    const title = cfg.name ? '<b>' + esc(cfg.name) + '</b> — ' : '';

    let text;
    if (cfg.kind === 'week') {
      const days = (preset && preset.days) || {};
      text = groups.map(g => {
        const week = ((preset && preset.data) || {})[g] || {};
        const lines = ['🗓 ' + title + '<b>недельный график, ' + label(g) + '</b>'];
        Object.keys(week).sort((x, y) => x - y).forEach(d => {
          const [off, maybe] = intervals(week[d]);
          let s = off.join(', ') || 'нет';
          if (maybe.length) s += ' (возможно: ' + maybe.join(', ') + ')';
          lines.push(esc(days[d] || d) + ': ' + s);
        });
        return lines.join('\n');
      }).join('\n\n') || (title + 'очередь для этого адреса на сайте не указана.');
      if (problem) text = '⚠️ ' + esc(problem) + '\n\n' + text;
    } else {
      const parts = [title + '<b>ДТЕК Дніпровські ЕМ — текущее состояние</b>'];
      parts.push('📍 ' + esc(cfg.city) + ', ' + esc(cfg.street) + ', ' + esc(cfg.house));
      if (problem) parts.push('⚠️ ' + esc(problem));
      notices.forEach(n => parts.push('📢 ' + esc(n)));
      if (outage) parts.push(fmtOutage(outage, msgs, upd));
      groups.forEach(g => {
        const lines = ['<b>' + label(g) + '</b>'];
        Object.keys((fact && fact.data) || {}).sort().forEach(ts => {
          const day = fact.data[ts][g];
          if (day) lines.push('<u>' + dayLabel(ts) + '</u>\n' + fmtDay(day));
        });
        parts.push(lines.join('\n'));
      });
      if (fact && fact.update) parts.push('<i>Обновлено на сайте: ' + esc(fact.update) + '</i>');
      parts.push(URL);
      text = parts.join('\n\n');
    }
    done({ok: true, text});
  }

  window.__dtekRun = function (cfg) {
    run(cfg).catch(e => done({ok: false, error: String(e && e.message || e)}));
  };
})();
