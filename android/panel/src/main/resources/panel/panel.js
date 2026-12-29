'use strict';
(function () {
  var HANDSHAKE = 'yajarvis-panel-port-v1';
  var MAX_ID = 1000000000;
  var TEXT = {
    ready: 'Настройки ЯДжарвис загружены.',
    noPort: 'Связь с приложением не установлена: здесь изменения недоступны. Изменить настройки можно в настройках приложения ЯДжарвис.',
    port: 'Связь с приложением установлена.',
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

  function canWrite() {
    return port !== null && pendingId === 0 && state !== null;
  }

  function validState(value) {
    return value !== null && typeof value === 'object' &&
      typeof value.revision === 'number' && Array.isArray(value.settings);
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

  function render() {
    var root = byId('settings');
    rememberFocus(root);
    while (root.firstChild) {
      root.removeChild(root.firstChild);
    }
    byId('link').textContent = port === null ? TEXT.noPort : TEXT.port;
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

  function onPortMessage(event) {
    if (pendingId === 0 || typeof event.data !== 'string' || event.data.length > 65536) {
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
    if (reply.id !== pendingId && reply.id !== 0) {
      return;
    }
    pendingId = 0;
    var body = reply.body !== null && typeof reply.body === 'object' ? reply.body : {};
    if (reply.status === 200 && validState(body)) {
      state = body;
      setStatus(TEXT.saved);
    } else if (reply.status === 409 && validState(body.state)) {
      state = body.state;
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
        if (pendingId === 0 || pendingId === recoverId) {
          pendingId = 0;
          state = body;
        }
        recoverId = 0;
        setStatus(TEXT.ready);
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
   * yet admitted, it can apply later; the next change then gets 409 with the current state. A late reply for the
   * dropped write does not match pendingId and is ignored.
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
