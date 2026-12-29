'use strict';
(function () {
  var HANDSHAKE = 'yajarvis-panel-port-v1';
  var MAX_ID = 1000000000;
  /*
   * 2^53 - 1, the largest integer that a JavaScript number holds exactly. The page refuses a state with a larger
   * revision (the number may be rounded) and sends no write at this revision, so the reply revision stays exact.
   * The native store allows more; at this limit only the native settings can change values.
   */
  var MAX_REVISION = 9007199254740991;
  var TEXT = {
    ready: 'Настройки ЯДжарвис загружены.',
    noPort: 'Связь с приложением не установлена: здесь изменения недоступны. Изменить настройки можно в настройках приложения ЯДжарвис.',
    port: 'Связь с приложением установлена.',
    limit: 'Здесь изменения недоступны: номер версии настроек слишком большой. Изменить настройки можно в настройках приложения ЯДжарвис.',
    saving: 'Сохранение…',
    saved: 'Сохранено.',
    stale: 'Настройки изменились в приложении. Показаны текущие значения, повторите изменение.',
    rejected: 'Джарвис отклонил изменение. Ничего не изменено.',
    failed: 'Не удалось сохранить. Ничего не изменено.',
    closed: 'Панель закрыта в приложении.',
    loadFailed: 'Не удалось загрузить настройки.',
    restrictOn: 'Пункт показан. Здесь его можно только скрыть. Скрытие не останавливает уже запущенную проверку.',
    restrictOff: 'Пункт скрыт. Показать его снова можно только в настройках приложения ЯДжарвис.'
  };

  var state = null;
  var port = null;
  var linked = false;
  var pendingId = 0;
  var recoverId = 0;
  var lastId = 0;
  var focusId = '';

  function byId(id) {
    return document.getElementById(id);
  }

  function make(tag, className, text) {
    var node = document.createElement(tag);
    if (className) {
      node.className = className;
    }
    if (typeof text === 'string') {
      node.textContent = text;
    }
    return node;
  }

  function setStatus(text) {
    byId('status').textContent = text;
  }

  function atLimit() {
    return state !== null && state.revision >= MAX_REVISION;
  }

  function canWrite() {
    return port !== null && pendingId === 0 && state !== null && !atLimit();
  }

  function validState(value) {
    return value !== null && typeof value === 'object' && Number.isSafeInteger(value.revision) &&
      value.revision >= 0 && value.revision <= MAX_REVISION && Array.isArray(value.settings);
  }

  /*
   * The page keeps the newest state only: a state with a lower revision than the shown one never replaces it.
   * The store gives each change a new, higher revision, so an equal revision is the same state.
   * Returns true when the state was taken.
   */
  function adopt(next) {
    if (state === null || next.revision >= state.revision) {
      state = next;
      return true;
    }
    return false;
  }

  function safeId(value) {
    return String(value).replace(/[^a-z0-9_]/g, '-');
  }

  /*
   * A choice is a native radio group: a fieldset with a legend, one labelled radio per option. No select, so the
   * WebView opens no system popup window (that window would take the focus and the app would close the panel).
   * The browser gives the keyboard behaviour: Tab enters the group, the arrow keys move and select. A change
   * sends one write with the current revision, as the old select did; a click on the checked option sends none.
   */
  function choiceGroup(item, controlId) {
    var group = make('fieldset', 'choices');
    group.id = controlId;
    group.appendChild(make('legend', 'name', String(item.label)));
    item.options.forEach(function (option) {
      var choice = make('label', 'choice', String(option.label));
      var radio = make('input');
      radio.type = 'radio';
      radio.name = controlId;
      radio.id = controlId + '-' + safeId(option.id);
      radio.value = String(option.id);
      radio.checked = option.id === item.value;
      radio.disabled = !canWrite();
      radio.addEventListener('change', function () {
        if (radio.checked) {
          send(item.key, radio.value);
        }
      });
      choice.insertBefore(radio, choice.firstChild);
      group.appendChild(choice);
    });
    return group;
  }

  function row(item) {
    var wrap = make('div', 'row');
    var controlId = 'setting-' + safeId(item.key);
    if (item.kind === 'choice' && Array.isArray(item.options)) {
      wrap.appendChild(choiceGroup(item, controlId));
      return wrap;
    }
    var label = make('label', 'name', String(item.label));
    label.htmlFor = controlId;
    wrap.appendChild(label);
    var control = null;
    if (item.kind === 'flag') {
      var restrictOnly = item.web === 'restrict_only';
      control = make('input');
      control.type = 'checkbox';
      control.checked = item.value === true;
      control.disabled = !canWrite() || (restrictOnly && item.value !== true);
      control.addEventListener('change', function () {
        if (restrictOnly && control.checked) {
          control.checked = false;
          return;
        }
        send(item.key, control.checked);
      });
      wrap.appendChild(control);
      if (restrictOnly) {
        wrap.appendChild(make('p', 'hint', item.value === true ? TEXT.restrictOn : TEXT.restrictOff));
      }
    }
    if (control !== null) {
      control.id = controlId;
    }
    return wrap;
  }

  /*
   * render() builds the controls again, so the focused control is a new node. Keep the id of a focused setting
   * control and focus the new node with that id when it is enabled. During a write the controls are disabled:
   * the id stays and the render of the reply restores the focus. Focus on another element (the reload button)
   * drops the id, so the focus never jumps back.
   */
  function rememberFocus(root) {
    var active = document.activeElement;
    if (active !== null && active !== document.body) {
      focusId = active.id && root.contains(active) ? active.id : '';
    }
  }

  function restoreFocus() {
    if (focusId === '') {
      return;
    }
    var target = byId(focusId);
    if (target !== null && !target.disabled) {
      target.focus();
      focusId = '';
    }
  }

  /* The footer about hidden diagnostic entries shows only when the page has a restrict-only setting. */
  function hasRestrictOnly() {
    return state !== null && state.settings.some(function (item) {
      return item !== null && typeof item === 'object' && item.web === 'restrict_only';
    });
  }

  /*
   * YJ-140: the page text size follows the accepted "Размер текста" value of the shown state. Only the three known
   * option ids count; no state, a missing key or any other value gives 'normal'. render() is the only caller and
   * runs after each adopted state (read, write reply, late reply), so the size never stays at an older value.
   * The value goes only into one data attribute of the root element; panel.css maps it to the root font size.
   */
  var TEXT_SCALES = ['normal', 'large', 'huge'];

  function textScale() {
    var scale = 'normal';
    if (state !== null) {
      state.settings.forEach(function (item) {
        if (item !== null && typeof item === 'object' && item.key === 'display.text_scale' && item.kind === 'choice' &&
            TEXT_SCALES.indexOf(item.value) >= 0) {
          scale = item.value;
        }
      });
    }
    return scale;
  }

  function render() {
    var root = byId('settings');
    rememberFocus(root);
    while (root.firstChild) {
      root.removeChild(root.firstChild);
    }
    byId('link').textContent = port === null ? TEXT.noPort : (atLimit() ? TEXT.limit : TEXT.port);
    byId('diagnostics').hidden = !hasRestrictOnly();
    document.documentElement.dataset.textScale = textScale();
    if (state === null) {
      return;
    }
    var section = null;
    var groupId = '';
    state.settings.forEach(function (item) {
      if (section === null || item.group !== groupId) {
        groupId = item.group;
        section = make('section', 'group');
        section.appendChild(make('h2', null, String(item.groupLabel)));
        root.appendChild(section);
      }
      section.appendChild(row(item));
    });
    restoreFocus();
  }

  function send(key, value) {
    if (!canWrite()) {
      render();
      return;
    }
    lastId = lastId >= MAX_ID ? 1 : lastId + 1;
    pendingId = lastId;
    var message = { type: 'write', id: pendingId, revision: state.revision };
    message[key] = value;
    setStatus(TEXT.saving);
    render();
    port.postMessage(JSON.stringify(message));
  }

  /*
   * A reply for a write that the page no longer waits for: "Обновить" dropped the wait, and the write applied
   * later. The page takes only a newer state from it and never sends again. "Сохранено." shows only when no
   * other write waits; that write gets its own status.
   */
  function lateReply(status, body) {
    var next = status === 200 ? body : (status === 409 ? body.state : null);
    if (!validState(next) || !adopt(next)) {
      return;
    }
    if (status === 200 && pendingId === 0) {
      setStatus(TEXT.saved);
    }
    render();
  }

  function onPortMessage(event) {
    if (typeof event.data !== 'string' || event.data.length > 65536) {
      return;
    }
    var reply;
    try {
      reply = JSON.parse(event.data);
    } catch (ignored) {
      return;
    }
    if (reply === null || typeof reply !== 'object' || reply.type !== 'result') {
      return;
    }
    var body = reply.body !== null && typeof reply.body === 'object' ? reply.body : {};
    if (pendingId === 0 || (reply.id !== pendingId && reply.id !== 0)) {
      lateReply(reply.status, body);
      return;
    }
    pendingId = 0;
    if (reply.status === 200 && validState(body)) {
      adopt(body);
      setStatus(TEXT.saved);
    } else if (reply.status === 409 && validState(body.state)) {
      adopt(body.state);
      setStatus(TEXT.stale);
    } else if (reply.status === 422) {
      setStatus(TEXT.rejected);
    } else if (reply.status === 410) {
      port = null;
      setStatus(TEXT.closed);
    } else {
      setStatus(TEXT.failed);
    }
    render();
  }

  function load() {
    fetch('/api/state', { method: 'GET', credentials: 'omit', cache: 'no-store', redirect: 'error' })
      .then(function (response) {
        if (!response.ok) {
          throw new Error('status');
        }
        return response.json();
      })
      .then(function (body) {
        if (!validState(body)) {
          throw new Error('shape');
        }
        if (pendingId !== 0 && pendingId === recoverId) {
          pendingId = 0;
          adopt(body);
          setStatus(TEXT.ready);
        } else if (pendingId === 0 && adopt(body)) {
          setStatus(TEXT.ready);
        }
        recoverId = 0;
        render();
      })
      .catch(function () {
        recoverId = 0;
        setStatus(TEXT.loadFailed);
      });
  }

  /*
   * A lost reply leaves pendingId set and keeps the controls disabled. The reload button stays enabled: it reads
   * the stored state and then drops the wait for that write. It never sends the write again. The app answers a
   * read only after an admitted write ended, so the state shows the result of that write. If the write was not
   * yet admitted, it can apply later. Its late reply goes to lateReply: the page takes its state only when it
   * is newer, so the page does not keep the old value. If that reply is lost too, the next change gets 409 with
   * the current state. Each state goes through adopt, so a slow read never brings back an older revision.
   */
  function reload() {
    recoverId = pendingId;
    load();
  }

  /*
   * The app posts the handshake with the exact target origin of this page. A message from the app has no
   * window source. A message from another window always has a source and a non-empty origin. The guard
   * accepts no source and an origin that is empty or the own origin of the page. These values are not yet
   * recorded on the device: if the platform gives other values, the guard ignores the handshake, the page
   * stays read-only and the native settings stay the only place for changes (safe failure).
   */
  function fromApp(event) {
    return event.source === null && (event.origin === '' || event.origin === window.origin);
  }

  window.addEventListener('message', function (event) {
    if (linked || !fromApp(event) || event.data !== HANDSHAKE || !event.ports || event.ports.length !== 1) {
      return;
    }
    linked = true;
    port = event.ports[0];
    port.onmessage = onPortMessage;
    render();
  });

  byId('reload').addEventListener('click', reload);
  render();
  load();
})();
