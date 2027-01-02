package ru.akvine.zond.ui;

import lombok.experimental.UtilityClass;

/**
 * Страница Zond в браузере: выбор папки и настроек, запуск сканирования, ход проверки, отчет и список правил.
 * Страница самодостаточна - стили и скрипт внутри, с сервером она общается запросами к /api
 */
@UtilityClass
class UiPage {
    private static final String TOKEN_PLACE = "%TOKEN%";

    private static final String STYLE = """
            :root {
              --bg: #f6f7f9; --panel: #ffffff; --text: #1c2330; --muted: #5f6b7c; --border: #d9dee6;
              --accent: #1f5e9c; --accent-text: #ffffff; --error: #b42318;
            }
            @media (prefers-color-scheme: dark) {
              :root {
                --bg: #14171c; --panel: #1d2128; --text: #e6e9ee; --muted: #9aa4b2; --border: #313743;
                --accent: #7aa7ff; --accent-text: #14171c; --error: #ff8a7a;
              }
            }
            * { box-sizing: border-box; }
            body { margin: 0; background: var(--bg); color: var(--text);
                   font: 14px/1.5 system-ui, -apple-system, "Segoe UI", sans-serif; }
            header { display: flex; flex-wrap: wrap; align-items: center; gap: 8px 16px; padding: 10px 20px;
                     background: var(--panel); border-bottom: 1px solid var(--border); position: sticky; top: 0;
                     z-index: 2; }
            .brand { font-size: 18px; font-weight: 700; }
            .brand span { font-size: 13px; font-weight: 400; color: var(--muted); margin-left: 6px; }
            nav { display: flex; gap: 6px; flex: 1; }
            button { font: inherit; cursor: pointer; border-radius: 6px; border: 1px solid var(--border);
                     background: var(--panel); color: var(--text); padding: 6px 14px; }
            button:disabled { opacity: .55; cursor: default; }
            .tab[aria-pressed="true"] { background: var(--text); border-color: var(--text); color: var(--bg); }
            .primary { background: var(--accent); border-color: var(--accent); color: var(--accent-text); font-weight: 600; }
            main { max-width: 1280px; margin: 0 auto; padding: 16px 20px 32px; }
            .panel { background: var(--panel); border: 1px solid var(--border); border-radius: 8px; padding: 16px;
                     margin-bottom: 16px; }
            .field { display: flex; flex-direction: column; gap: 4px; color: var(--muted); font-size: 13px; }
            .row { display: flex; gap: 8px; align-items: center; }
            input[type="text"], input[type="search"], input[type="number"], select {
              font: inherit; color: var(--text); background: var(--bg); border: 1px solid var(--border);
              border-radius: 6px; padding: 7px 10px; width: 100%; min-width: 0; }
            .grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(210px, 1fr)); gap: 12px 16px;
                    margin-top: 12px; align-items: end; }
            .scope { padding-block: 12px; border-bottom: 1px solid var(--border); }
            .scope .grid { margin-top: 0; align-items: start; }
            .scope select { text-overflow: ellipsis; }
            .scope .field { min-width: 0; }
            .scope .message { margin-top: 6px; font-size: 13px; overflow-wrap: anywhere; }
            #reloadBranches { flex-shrink: 0; }
            .check { display: flex; align-items: center; gap: 8px; padding-bottom: 7px; }
            .actions { display: flex; align-items: center; gap: 12px; margin-top: 16px; }
            .message { color: var(--muted); }
            .message.error { color: var(--error); }
            .browser { border: 1px solid var(--border); border-radius: 6px; margin-top: 8px; }
            .browser-head { display: flex; gap: 8px; align-items: center; padding: 8px 10px;
                            border-bottom: 1px solid var(--border); }
            .browser-head span { flex: 1; min-width: 0; overflow-wrap: anywhere; font-weight: 600; }
            .dirs { max-height: 260px; overflow-y: auto; padding: 6px; display: flex; flex-wrap: wrap; gap: 6px; }
            .dirs button { padding: 4px 10px; overflow-wrap: anywhere; }
            .pager { display: flex; flex-wrap: wrap; align-items: center; gap: 6px; color: var(--muted);
                     font-size: 13px; font-variant-numeric: tabular-nums; }
            .pager button { padding: 3px 8px; }
            .pager input[type="number"] { width: 5em; padding: 3px 4px; }
            #dirPages { padding: 6px 10px; border-top: 1px solid var(--border); }
            .bar { height: 10px; border-radius: 999px; background: var(--bg); border: 1px solid var(--border);
                   overflow: hidden; }
            #barFill { height: 100%; width: 0; background: var(--accent); transition: width .3s; }
            .muted { color: var(--muted); }
            #ruleCount { white-space: nowrap; }
            #result { scroll-margin-top: 64px; }
            #progressText { margin-top: 8px; }
            .result-head { display: flex; flex-wrap: wrap; gap: 8px 24px; align-items: baseline;
                           margin-bottom: 12px; }
            #summary { flex: 1; min-width: 260px; }
            .exports a { color: var(--accent); margin-left: 8px; cursor: pointer; }
            iframe { width: 100%; height: calc(100vh - 150px); min-height: 480px; border: 1px solid var(--border);
                     border-radius: 6px; background: var(--bg); }
            .rule { display: grid; grid-template-columns: 76px minmax(0, 1fr) auto; gap: 4px 12px; padding: 8px 4px;
                    border-bottom: 1px solid var(--border); }
            .rule:last-child { border-bottom: 0; }
            .rule .code { color: var(--muted); font-variant-numeric: tabular-nums; }
            .rule .name { font-weight: 600; overflow-wrap: anywhere; }
            .rule .about { color: var(--muted); font-size: 13px; }
            .rule .buttons { display: flex; gap: 6px; align-items: start; }
            .rule .buttons button { padding: 2px 10px; font-size: 13px; }
            .rule.off .name { text-decoration: line-through; }
            .stopped { position: fixed; inset: 0; display: flex; align-items: center; justify-content: center;
                       background: var(--bg); font-size: 18px; z-index: 3; }
            [hidden] { display: none !important; }
            """;

    private static final String BODY = """
            <header>
            <div class="brand">Zond<span id="version"></span></div>
            <nav>
            <button type="button" class="tab" id="tabScan" aria-pressed="true">Сканирование</button>
            <button type="button" class="tab" id="tabRules" aria-pressed="false">Правила</button>
            </nav>
            <button type="button" id="stop">Завершить</button>
            </header>
            <main>
            <section id="scanView">
            <div class="panel">
            <label class="field" for="path">Что проверять</label>
            <div class="row">
            <input id="path" type="text" placeholder="Папка проекта или .java-файл">
            <button type="button" id="browse">Обзор</button>
            </div>
            <div id="browser" class="browser" hidden>
            <div class="browser-head"><span id="browserPath"></span>
            <button type="button" id="choose" class="primary">Выбрать эту папку</button>
            <button type="button" id="closeBrowser">Закрыть</button></div>
            <div id="dirs" class="dirs"></div>
            <div class="pager" id="dirPages" role="group" aria-label="Страницы папок" hidden></div>
            </div>
            <div class="scope">
            <div class="grid">
            <label class="field">Область сканирования
            <select id="scope">
            <option value="all">Все файлы</option>
            <option value="branch">Изменения ветки Git</option>
            <option value="working">Изменения рабочей копии</option>
            </select></label>
            <div id="branchField" class="field" hidden>
            <label for="branch">Проверить ветку</label>
            <div class="row"><select id="branch" disabled></select>
            <button type="button" id="reloadBranches" aria-label="Обновить список веток">Обновить</button></div>
            <div class="pager" id="branchPages" role="group" aria-label="Страницы веток" hidden></div>
            </div>
            <div id="baseField" class="field" hidden>
            <label for="base">Сравнить с веткой, тегом или коммитом</label>
            <input id="base" list="bases" type="text" autocomplete="off" placeholder="Например, main или origin/main">
            <datalist id="bases"></datalist>
            <div class="pager" id="basePages" role="group" aria-label="Страницы баз сравнения" hidden></div>
            </div>
            <label id="workingField" class="field" hidden>С чем сравнивать в Git (пусто — с HEAD)
            <input id="changedSince" type="text" placeholder="main, origin/main, v1.2.0"></label>
            </div>
            <label id="impactField" hidden><input type="checkbox" id="includeImpacted">
            Также искать новые проблемы в неизменённых файлах Git (две полные проверки)</label>
            <div id="scopeHint" class="message" aria-live="polite" hidden></div>
            </div>
            <div class="grid">
            <label class="field">Минимальный уровень<select id="minLevel"></select></label>
            <label class="field">Минимальная уверенность<select id="minConfidence"></select></label>
            <label class="field">Потоки (0 — по числу ядер)<input id="threads" type="number" min="0" max="128"></label>
            <label class="check"><input id="skipTests" type="checkbox">Пропускать каталоги test</label>
            </div>
            <div class="grid">
            <label class="field">Только эти правила (пусто — все)
            <input id="onlyRules" type="text" placeholder="privacy или jr:510, jr:511"></label>
            <label class="field">Отключить правила
            <input id="disabledRules" type="text" placeholder="jr:40, MagicNumberRule"></label>
            <label class="field">Не проверять пути
            <input id="exclude" type="text" placeholder="generated, **/dto/**, *Mapper.java"></label>
            </div>
            <div class="actions">
            <button type="button" id="scan" class="primary" disabled>Сканировать</button>
            <button type="button" id="privacyPreset" disabled aria-pressed="false">Выбрать поиск чувствительных данных</button>
            <span id="message" class="message" role="status"></span>
            </div>
            </div>
            <div id="progress" class="panel" hidden>
            <div class="bar"><div id="barFill"></div></div>
            <div id="progressText" class="muted"></div>
            </div>
            <div id="result" class="panel" hidden>
            <div class="result-head">
            <div id="summary"></div>
            <div class="exports">Скачать отчёт:<a data-format="html">HTML</a><a data-format="md">Markdown</a>
            <a data-format="xlsx">Excel</a><a data-format="sarif">SARIF</a><a data-format="txt">текст</a></div>
            </div>
            <iframe id="report" title="Отчёт о сканировании"></iframe>
            </div>
            </section>
            <section id="rulesView" hidden>
            <div class="panel">
            <div class="row">
            <input id="ruleSearch" type="search" placeholder="Поиск: код, имя, тип, описание">
            <span id="ruleCount" class="muted"></span>
            </div>
            <div id="rules"></div>
            </div>
            </section>
            </main>
            <div id="stopped" class="stopped" hidden>Zond остановлен. Вкладку можно закрыть.</div>
            """;

    private static final String SCRIPT = """
            const TOKEN = '%TOKEN%';
            const POLL_MS = 700;
            const byId = id => document.getElementById(id);
            const headers = { 'X-Zond-Token': TOKEN };
            let rules = [];
            let browsed = '';
            let browseRequest = 0;
            const directoryPages = new Map();
            let stopArmed = false;
            let justScanned = false;
            let busy = false;
            let branchRequest = 0;
            let branchTimer;
            let suggestedBase = '';

            async function request(path, options) {
              const response = await fetch(path, options);
              let data = {};
              try { data = await response.json(); } catch (ignored) { data = {}; }
              if (!response.ok) { throw new Error(data.error || ('Ошибка ' + response.status)); }
              return data;
            }
            const get = path => request(path, { headers });
            const post = (path, values) => request(path, {
              method: 'POST',
              headers: Object.assign({ 'Content-Type': 'application/x-www-form-urlencoded' }, headers),
              body: new URLSearchParams(values || {}).toString()
            });

            function say(text, isError) {
              const message = byId('message');
              message.textContent = text;
              message.className = isError ? 'message error' : 'message';
            }
            function fill(select, values, chosen) {
              select.textContent = '';
              for (const value of values) {
                const option = document.createElement('option');
                option.value = value.value;
                option.textContent = value.title;
                option.hidden = Boolean(value.hidden);
                option.selected = value.value === chosen;
                select.appendChild(option);
              }
            }
            function pager(id) {
              const box = byId(id);
              const previous = document.createElement('button');
              const next = document.createElement('button');
              const number = document.createElement('input');
              const count = document.createElement('span');
              previous.type = next.type = 'button';
              previous.textContent = 'Назад';
              next.textContent = 'Далее';
              number.type = 'number';
              number.min = 1;
              number.setAttribute('aria-label', 'Номер страницы');
              number.addEventListener('keydown', event => {
                if (event.key === 'Enter') { number.blur(); }
              });
              count.setAttribute('aria-live', 'polite');
              box.append(previous, number, count, next);
              return (page, pages, go) => {
                box.hidden = pages <= 1;
                previous.disabled = page <= 1;
                next.disabled = page >= pages;
                previous.onclick = () => go(page - 1);
                next.onclick = () => go(page + 1);
                number.value = page;
                number.max = pages;
                count.textContent = 'из ' + pages;
                number.onchange = () => {
                  if (number.value && number.validity.valid) { go(number.valueAsNumber); }
                  else { number.value = page; }
                };
              };
            }
            const showDirPages = pager('dirPages');
            const showBranchPages = pager('branchPages');
            const showBasePages = pager('basePages');

            function setBusy(scanning) {
              busy = scanning;
              byId('privacyPreset').disabled = scanning;
              refreshScanButton();
              byId('scan').textContent = busy ? 'Идёт сканирование' : 'Сканировать';
              byId('progress').hidden = !busy;
            }

            function refreshScanButton() {
              const branch = byId('branch');
              const base = byId('base').value.trim() || suggestedBase;
              const ready = byId('scope').value !== 'branch'
                  || (!branch.disabled && branch.value && base && base !== branch.value);
              byId('scan').disabled = busy || !ready;
            }
            function scopeHint(text, isError = false) {
              const hint = byId('scopeHint');
              hint.hidden = !text;
              hint.textContent = text;
              hint.className = isError ? 'message error' : 'message';
              refreshScanButton();
            }
            function explainBranch() {
              const branch = byId('branch');
              if (branch.disabled) { return; }
              const base = byId('base').value.trim() || suggestedBase;
              if (!branch.value) {
                scopeHint('Выберите ветку для проверки.');
              } else if (!base) {
                scopeHint('Укажите ветку, тег или коммит для сравнения.');
              } else if (branch.value === base) {
                scopeHint('Выберите другую точку отсчёта для сравнения.', true);
              } else {
                scopeHint('Изменения в коммитах ветки «' + branch.value
                    + '» после расхождения с «' + base + '». Рабочие правки не входят.');
              }
            }
            function changeScope(selected = byId('branch').value) {
              const scope = byId('scope').value;
              byId('branchField').hidden = byId('baseField').hidden = scope !== 'branch';
              byId('workingField').hidden = scope !== 'working';
              byId('impactField').hidden = scope === 'all';
              if (scope === 'branch') {
                loadBranches(selected);
              } else {
                clearTimeout(branchTimer);
                branchRequest++;
                scopeHint(scope === 'working'
                    ? 'Включая незакоммиченные правки. Вне Git сравниваем с предыдущим сканированием.' : '');
              }
            }
            function projectChanged(delay) {
              byId('base').value = '';
              byId('branch').replaceChildren();
              if (byId('scope').value === 'branch') {
                loadBranches('', delay);
              }
            }
            function loadBranches(selected, delay = 0, page, basePage) {
              clearTimeout(branchTimer);
              // Путь может измениться до ответа сервера. Не подставляем ветки от предыдущего проекта.
              const requestId = ++branchRequest;
              const path = byId('path').value.trim();
              const branch = byId('branch');
              const base = byId('base');
              suggestedBase = '';
              branch.disabled = base.disabled = true;
              if (!page) {
                byId('branchPages').hidden = byId('basePages').hidden = true;
                byId('bases').replaceChildren();
              }
              base.placeholder = 'Например, main или origin/main';
              if (!path) {
                scopeHint('Укажите папку проекта с Git.');
                return;
              }
              scopeHint('Загружаем ветки Git…');
              branchTimer = setTimeout(async () => {
                try {
                  const params = new URLSearchParams({ path, branch: selected });
                  if (page) { params.set('page', page); }
                  if (basePage) { params.set('basePage', basePage); }
                  const data = await get('/api/branches?' + params);
                  if (requestId !== branchRequest) { return; }
                  if (!data.branches.length) {
                    branch.replaceChildren();
                    byId('bases').replaceChildren();
                    byId('branchPages').hidden = byId('basePages').hidden = true;
                    scopeHint('В репозитории пока нет веток с коммитами. Выберите режим «Все файлы».');
                    return;
                  }
                  const choice = data.selected;
                  const option = name => ({
                    value: name, title: name === data.current ? name + ' (текущая)' : name
                  });
                  const options = [{ value: '', title: 'Выберите ветку' }, ...data.branches.map(option)];
                  // Выбранная ветка остаётся в поле и в запросе сканирования, даже на другой странице.
                  if (choice && !data.branches.includes(choice)) {
                    options.push({ ...option(choice), hidden: true });
                  }
                  fill(branch, options, choice);
                  fill(byId('bases'), data.bases.map(option), '');
                  const requested = choice || selected;
                  showBranchPages(data.page, data.pages, next => loadBranches(requested, 0, next, data.basePage));
                  showBasePages(data.basePage, data.basePages, next => loadBranches(requested, 0, data.page, next));
                  branch.disabled = base.disabled = false;
                  suggestedBase = data.suggestedBase;
                  if (suggestedBase) {
                    base.placeholder = 'Автоматически (' + suggestedBase + ')';
                  }
                  if (selected && !choice) {
                    scopeHint('Ветка «' + selected + '» не найдена. Выберите другую ветку.', true);
                    return;
                  }
                  explainBranch();
                } catch (error) {
                  if (requestId === branchRequest) { scopeHint(error.message, true); }
                }
              }, delay);
            }

            let previousFilters = null;
            function applyPrivacyPreset() {
              const button = byId('privacyPreset');
              const rules = byId('onlyRules');
              const level = byId('minLevel');
              const confidence = byId('minConfidence');
              const tests = byId('skipTests');
              if (!previousFilters) {
                previousFilters = [rules.value, level.value, confidence.value, tests.checked];
                rules.value = 'privacy';
                level.value = 'INFO';
                confidence.value = 'SUSPICION';
                tests.checked = false;
                button.textContent = 'Вернуть прежние фильтры';
                say('Выбраны проверки утечек с учётом тестов и всех уровней уверенности. Исключения сохранены.');
              } else {
                [rules.value, level.value, confidence.value, tests.checked] = previousFilters;
                previousFilters = null;
                button.textContent = 'Выбрать поиск чувствительных данных';
                say('Прежние фильтры восстановлены.');
              }
              button.setAttribute('aria-pressed', String(previousFilters !== null));
            }

            async function loadState() {
              const state = await get('/api/state');
              byId('version').textContent = state.version;
              byId('path').value = state.path;
              fill(byId('minLevel'), state.levels, state.settings.minLevel);
              fill(byId('minConfidence'), state.confidences, state.settings.minConfidence);
              byId('threads').value = state.settings.threads;
              byId('skipTests').checked = state.settings.skipTests;
              byId('onlyRules').value = state.settings.onlyRules;
              byId('disabledRules').value = state.settings.disabledRules;
              byId('exclude').value = state.settings.exclude;
              const { branch, changedOnly, changedSince } = state.settings;
              byId('includeImpacted').checked = Boolean(state.settings.includeImpacted);
              byId('scope').value = branch ? 'branch' : changedOnly ? 'working' : 'all';
              byId(branch ? 'base' : 'changedSince').value = changedSince;
              changeScope(branch);
            }

            // Папки читает сервер: браузер не отдает странице настоящие пути на диске
            async function browse(path, page = directoryPages.get(path) || 1) {
              const requestId = ++browseRequest;
              byId('choose').disabled = true;
              try {
                const params = new URLSearchParams({ path, page });
                const data = await get('/api/dirs?' + params);
                if (requestId !== browseRequest) { return; }
                browsed = data.path;
                directoryPages.set(data.path, data.page);
                byId('browserPath').textContent = data.path;
                const list = byId('dirs');
                list.textContent = '';
                const add = (title, target) => {
                  const button = document.createElement('button');
                  button.type = 'button';
                  button.textContent = title;
                  button.addEventListener('click', () => browse(target));
                  list.appendChild(button);
                };
                if (data.parent) { add('.. (выше)', data.parent); }
                for (const root of data.roots) { add(root, root); }
                for (const dir of data.dirs) { add(dir.name, dir.path); }
                list.scrollTop = 0;
                showDirPages(data.page, data.pages, next => browse(data.path, next));
                byId('browser').hidden = false;
              } catch (error) {
                if (requestId === browseRequest) { say(error.message, true); }
              } finally {
                if (requestId === browseRequest) { byId('choose').disabled = false; }
              }
            }
            function closeBrowser() {
              browseRequest++;
              directoryPages.clear();
              byId('browser').hidden = true;
            }

            async function startScan() {
              if (byId('scan').disabled) { return; }
              say('', false);
              const scope = byId('scope').value;
              setBusy(true);
              try {
                await post('/api/scan', {
                  path: byId('path').value,
                  minLevel: byId('minLevel').value,
                  minConfidence: byId('minConfidence').value,
                  threads: byId('threads').value,
                  skipTests: byId('skipTests').checked,
                  scope,
                  changedOnly: scope !== 'all',
                  includeImpacted: byId('includeImpacted').checked,
                  branch: scope === 'branch' ? byId('branch').value : '',
                  onlyRules: byId('onlyRules').value,
                  disabledRules: byId('disabledRules').value,
                  exclude: byId('exclude').value,
                  changedSince: scope === 'branch' ? byId('base').value
                      : scope === 'working' ? byId('changedSince').value : ''
                });
                byId('result').hidden = true;
                justScanned = true;
                show({ running: true, finished: 0, total: 0, rule: '' });
                setTimeout(poll, POLL_MS);
              } catch (error) {
                setBusy(false);
                say(error.message, true);
              }
            }
            async function poll() {
              try {
                const status = await get('/api/status');
                show(status);
                if (status.running) { setTimeout(poll, POLL_MS); }
              } catch (error) {
                setBusy(false);
                say('Связь со страницей потеряна: ' + error.message, true);
              }
            }
            function show(status) {
              if (status.running) {
                setBusy(true);
                const share = status.total > 0 ? Math.round(100 * status.finished / status.total) : 0;
                byId('barFill').style.width = share + '%';
                byId('progressText').textContent = status.total > 0
                    ? 'Правило ' + Math.min(status.finished + 1, status.total) + ' из ' + status.total + ': ' + status.rule
                    : 'Загрузка и разбор кода';
                return;
              }
              setBusy(false);
              if (status.error) {
                say('Ошибка: ' + status.error, true);
              } else if (status.result) {
                const result = status.result;
                const files = result.changedFiles === null ? 'файлов проверено: ' + result.files
                    : 'изменённых файлов проверено: ' + result.changedFiles;
                byId('summary').textContent = 'Найдено проблем: ' + result.violations + ' · ' + files
                    + ' · правил: ' + result.rules + ' · время: ' + result.time + ' · ' + result.path;
                const reportQuery = '?token=' + TOKEN + '&scan=' + status.scan;
                byId('report').src = '/report' + reportQuery;
                for (const link of document.querySelectorAll('.exports a')) {
                  link.href = '/api/export' + reportQuery + '&format=' + link.dataset.format;
                }
                byId('result').hidden = false;
                // Отчет только что готов - показываем его; при простом открытии страницы она остается наверху
                if (justScanned) {
                  justScanned = false;
                  byId('result').scrollIntoView({ behavior: 'smooth', block: 'start' });
                }
              }
            }

            // Список запрашивается при каждом открытии вкладки: отключенные правила в нем зависят от настроек
            async function loadRules() {
              rules = await get('/api/rules');
              renderRules();
            }
            function renderRules() {
              const query = byId('ruleSearch').value.trim().toLowerCase();
              const list = byId('rules');
              list.textContent = '';
              let count = 0;
              for (const rule of rules) {
                const text = (rule.code + ' ' + rule.name + ' ' + rule.type + ' ' + rule.level + ' '
                    + rule.description).toLowerCase();
                if (query && !text.includes(query)) { continue; }
                count++;
                const row = document.createElement('div');
                row.className = rule.active ? 'rule' : 'rule off';
                const part = (className, value) => {
                  const element = document.createElement('div');
                  element.className = className;
                  element.textContent = value;
                  return element;
                };
                const body = document.createElement('div');
                body.appendChild(part('name', rule.name));
                body.appendChild(part('about', rule.type + ' · ' + rule.level + (rule.active ? '' : ' · выключено')));
                body.appendChild(part('about', rule.description));
                const buttons = document.createElement('div');
                buttons.className = 'buttons';
                const action = (title, field) => {
                  const button = document.createElement('button');
                  button.type = 'button';
                  button.textContent = title;
                  button.addEventListener('click', () => addRule(field, rule.code));
                  buttons.appendChild(button);
                };
                action('Только это', 'onlyRules');
                action('Отключить', 'disabledRules');
                row.appendChild(part('code', rule.code));
                row.appendChild(body);
                row.appendChild(buttons);
                list.appendChild(row);
              }
              byId('ruleCount').textContent = 'Показано: ' + count + ' из ' + rules.length;
            }
            // Код правила дописывается в поле на вкладке сканирования
            function addRule(field, code) {
              const input = byId(field);
              const codes = input.value.split(',').map(value => value.trim()).filter(value => value);
              if (!codes.includes(code)) { codes.push(code); }
              input.value = codes.join(', ');
              openTab('scan');
              say('Правило ' + code + ' добавлено в поле «'
                  + (field === 'onlyRules' ? 'Только эти правила' : 'Отключить правила') + '»', false);
            }

            function openTab(name) {
              byId('scanView').hidden = name !== 'scan';
              byId('rulesView').hidden = name !== 'rules';
              byId('tabScan').setAttribute('aria-pressed', String(name === 'scan'));
              byId('tabRules').setAttribute('aria-pressed', String(name === 'rules'));
              if (name === 'rules') { loadRules().catch(error => say(error.message, true)); }
            }
            // Завершение со второго нажатия: случайный щелчок не должен останавливать приложение
            async function stop() {
              const button = byId('stop');
              if (!stopArmed) {
                stopArmed = true;
                button.textContent = 'Нажмите ещё раз, чтобы завершить';
                setTimeout(() => { stopArmed = false; button.textContent = 'Завершить'; }, 4000);
                return;
              }
              try { await post('/api/stop'); } catch (ignored) { /* сервер мог остановиться раньше ответа */ }
              byId('stopped').hidden = false;
            }

            byId('tabScan').addEventListener('click', () => openTab('scan'));
            byId('tabRules').addEventListener('click', () => openTab('rules'));
            byId('browse').addEventListener('click', () => browse(byId('path').value));
            byId('choose').addEventListener('click', () => {
              byId('path').value = browsed;
              closeBrowser();
              projectChanged(0);
            });
            byId('path').addEventListener('input', () => {
              closeBrowser();
              projectChanged(350);
            });
            byId('scope').addEventListener('change', () => changeScope());
            byId('branch').addEventListener('change', () => loadBranches(byId('branch').value));
            byId('reloadBranches').addEventListener('click', () => loadBranches(byId('branch').value));
            byId('base').addEventListener('input', explainBranch);
            byId('closeBrowser').addEventListener('click', closeBrowser);
            byId('scan').addEventListener('click', startScan);
            byId('path').addEventListener('keydown', event => { if (event.key === 'Enter') { startScan(); } });
            byId('ruleSearch').addEventListener('input', renderRules);
            byId('stop').addEventListener('click', stop);
            byId('privacyPreset').addEventListener('click', applyPrivacyPreset);
            loadState().then(poll).catch(error => say(error.message, true));
            """;

    /**
     * @param token ключ сеанса из букв и цифр: с ним страница обращается к серверу
     */
    public String render(String token) {
        return "<!doctype html>\n<html lang=\"ru\">\n<head>\n<meta charset=\"utf-8\">\n"
                + "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">\n"
                + "<title>Zond</title>\n"
                // Пустой значок: иначе браузер запросил бы /favicon.ico без ключа и получил отказ
                + "<link rel=\"icon\" href=\"data:,\">\n"
                + "<style>\n" + STYLE + "</style>\n</head>\n<body>\n" + BODY
                + "<script>\n" + SCRIPT.replace(TOKEN_PLACE, token) + "</script>\n</body>\n</html>\n";
    }
}
