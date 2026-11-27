(() => {
  'use strict';

  const controls = document.getElementById('controls');
  const refresh = document.getElementById('refresh');
  const status = document.getElementById('status');
  const mode = document.getElementById('mode-value');
  const groups = document.getElementById('groups');
  const tokenPattern = /^[A-Za-z0-9_-]{43}$/;
  const sessionKey = 'concord-panel-session';
  let session;
  let busy = false;

  class SessionEnded extends Error {}

  async function post(path, token, data) {
    const headers = { Authorization: `Bearer ${token}` };
    if (data) headers['Content-Type'] = 'application/json';
    let response;
    try {
      response = await fetch(path, {
        method: 'POST',
        mode: 'cors',
        credentials: 'omit',
        redirect: 'error',
        headers,
        body: data ? JSON.stringify(data) : undefined,
      });
    } catch {
      throw new SessionEnded();
    }
    if (response.status === 403 || response.status === 410) throw new SessionEnded();
    if (!response.ok) throw new Error();
    return response.json();
  }

  function element(tag, text) {
    const node = document.createElement(tag);
    if (text !== undefined) node.textContent = text;
    return node;
  }

  function groupCard(group, index) {
    const card = element('article');
    const heading = element('h3', group.name);
    heading.id = `group-${index}`;
    card.append(heading, element('p', group.current ? `当前选择：${group.current}` : '当前无选定节点'));
    if (!group.selectable || !group.members.length) return card;

    const form = element('form');
    form.method = 'post';
    form.action = '/selection';
    form.setAttribute('aria-labelledby', heading.id);
    const field = element('div');
    field.className = 'field';
    const select = element('select');
    select.id = `member-${index}`;
    select.name = 'proxy';
    select.required = true;
    const label = element('label', '节点');
    label.htmlFor = select.id;
    if (!group.members.includes(group.current)) {
      const empty = element('option', '请选择节点');
      empty.value = '';
      empty.disabled = true;
      empty.selected = true;
      select.append(empty);
    }
    for (const member of group.members) {
      const option = element('option', member);
      option.value = member;
      option.selected = member === group.current;
      select.append(option);
    }
    const submit = element('button', '切换节点');
    submit.type = 'submit';
    field.append(label, select);
    form.append(field, submit);
    form.addEventListener('submit', (event) => {
      event.preventDefault();
      update('/selection', { group: group.name, proxy: select.value }, '已切换节点。', select.id);
    });
    card.append(form);
    return card;
  }

  function render(state) {
    mode.value = state.mode;
    const cards = state.groups.map(groupCard);
    groups.replaceChildren(...(cards.length ? cards : [element('p', '当前配置没有可显示的策略组。')]));
    controls.hidden = false;
    refresh.hidden = false;
  }

  function setBusy(value) {
    busy = value;
    refresh.disabled = value;
    for (const control of controls.querySelectorAll('button, select')) control.disabled = value;
  }

  function showFailure(error) {
    const reopen = `请从 ${document.title} 首页重新打开。`;
    if (error instanceof SessionEnded) {
      session = undefined;
      try { sessionStorage.removeItem(sessionKey); } catch { /* Storage may be blocked. */ }
      controls.hidden = true;
      refresh.hidden = true;
      groups.replaceChildren();
      status.textContent = `面板会话已结束，${reopen}`;
    } else {
      status.textContent = session ? '无法完成操作，请刷新状态后重试。' : `无法连接本机面板，${reopen}`;
    }
  }

  async function update(path, data, message, focusId) {
    if (!session || busy) return;
    setBusy(true);
    status.textContent = '';
    try {
      render(await post(path, session, data));
      status.textContent = message;
    } catch (error) {
      showFailure(error);
    } finally {
      setBusy(false);
      if (session && focusId) document.getElementById(focusId)?.focus();
    }
  }

  document.getElementById('mode').addEventListener('submit', (event) => {
    event.preventDefault();
    update('/mode', { mode: mode.value }, '已应用出站模式。', mode.id);
  });
  refresh.addEventListener('click', () => update('/state', null, '已刷新状态。', refresh.id));
  document.addEventListener('visibilitychange', () => {
    if (!document.hidden) update('/state', null, '');
  });

  async function connect() {
    const ticket = location.hash.slice(1);
    if (tokenPattern.test(ticket)) {
      history.replaceState(null, '', '/');
      status.textContent = '正在连接本机面板…';
      try {
        session = (await post('/session', ticket)).session;
      } catch (error) {
        showFailure(error);
        return;
      }
      try { sessionStorage.setItem(sessionKey, session); } catch { /* Storage may be blocked. */ }
    } else {
      try { session = sessionStorage.getItem(sessionKey); } catch { /* Storage may be blocked. */ }
    }
    if (!tokenPattern.test(session || '')) return;
    refresh.hidden = false;
    await update('/state', null, '');
  }

  connect();
})();
