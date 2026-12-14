'use strict';

const $ = id => document.getElementById(id);
const mobile = matchMedia('(max-width: 800px)');
const input = $('prompt');
const feed = $('feed');
const conversations = [];
let current, controller, noticeTimer;
let documents = [];
let libraryOnly = false;
let selectedDoc = null;
let rankModel;

function element(tag, cls, text) {
  const el = document.createElement(tag);
  if (cls) el.className = cls;
  if (text != null) el.textContent = text;
  return el;
}
function icon(name) {
  const svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
  const use = document.createElementNS(svg.namespaceURI, 'use');
  use.setAttribute('href', '#' + name);
  svg.append(use);
  return svg;
}
function action(name, label, handler) {
  const btn = element('button', 'icon');
  btn.title = label;
  btn.setAttribute('aria-label', label);
  btn.append(icon(name));
  btn.onclick = handler;
  return btn;
}
function notify(message) {
  clearTimeout(noticeTimer);
  $('toast').textContent = message;
  $('toast').hidden = false;
  noticeTimer = setTimeout(() => $('toast').hidden = true, 4500);
}
async function api(path, options) {
  const res = await fetch('/api/' + path, options);
  if (!res.ok) {
    if (res.status === 401 && !path.startsWith('auth/')) {
      document.querySelectorAll('dialog[open]').forEach(d => d.close());
      promptLogin(false, false, '登录已失效，请重新登录。');
    }
    const body = await res.json().catch(() => ({}));
    throw Error(body.message || '请求失败，请稍后重试。');
  }
  return res;
}
async function status(showMessage = false) {
  try {
    const data = await (await api('status')).json();
    $('model').classList.toggle('ready', data.ready);
    $('model').querySelector('span').textContent = data.ready ? data.model : '模型离线';
    $('model').title = data.message + ' 点击刷新';
    if (showMessage || !data.ready) notify(data.message);
  } catch {
    $('model').classList.remove('ready');
    $('model').querySelector('span').textContent = '服务离线';
    notify('无法访问本机服务，请检查应用是否正在运行。');
  }
}
function syncChatRank() {
  const toggle = $('chat-rerank');
  toggle.parentElement.hidden = !rankModel?.available;
  toggle.checked = !!rankModel?.available && (current.rerank ?? rankModel.defaultEnabled);
  toggle.parentElement.title = rankModel?.model || '';
}
function mode(on, doc = null) {
  libraryOnly = on;
  selectedDoc = on ? doc : null;
  $('chat-options').hidden = !on;
  $('scope').hidden = !selectedDoc;
  $('scope').querySelector('span').textContent = selectedDoc ? selectedDoc.name : '';
  $('scope').title = selectedDoc ? '取消文档范围 · ' + selectedDoc.name : '';
  $('mode').setAttribute('aria-pressed', String(on));
  input.placeholder = on ? '输入问题，只从本地文档查找依据…' : '输入你的问题，或上传一份差旅文档…';
}

async function refreshDocs() {
  documents = await (await api('documents')).json();
  for (const session of conversations) {
    session.node.querySelectorAll('.source').forEach(labelVersion);
  }
  $('count').textContent = documents.length;
  $('docs').replaceChildren();
  for (const doc of documents) {
    const row = element('div', 'doc');
    const info = element('button', 'doc-open');
    info.title = '在「' + doc.name + '」中检索 · 版本 ' + doc.version.slice(0, 8);
    info.onclick = () => openLookup(doc.id);
    info.append(element('p', '', doc.name.replace(/\.[^.]+$/, '')), element('small', '',
      doc.name.split('.').pop().toUpperCase() + ' · ' + doc.parents + ' 父段 · ' + doc.chunks + ' 子段'));
    const remove = action('bin', '删除 ' + doc.name, async () => {
      if (!confirm('从本地知识库中删除「' + doc.name + '」？已显示的对话不会被删除。')) return;
      try {
        await api('documents/' + doc.id, { method: 'DELETE', headers: {'If-Match': '"' + doc.version + '"'} });
        await refreshDocs();
        if (selectedDoc?.id === doc.id) mode(true);
        for (const session of conversations) {
          if (session.selectedDoc?.id === doc.id) session.selectedDoc = null;
        }
        notify('已从知识库删除');
      } catch (err) { notify(err.message); }
    });
    row.append(icon('file'), info);
    if (doc.editable) row.append(remove);
    else info.title += ' · 来自 ' + doc.owner;
    $('docs').append(row);
  }
}
async function saveDocument(file, previous) {
  const body = new FormData();
  body.append('file', file);
  const condition = previous ? { 'If-Match': '"' + previous.version + '"' } : { 'If-None-Match':'*' };
  const doc = await (await api('documents', {
    method: 'POST', headers: {'X-Requested-With':'TravelDesk', ...condition}, body
  })).json();
  await refreshDocs();
  return doc;
}
function upload(file) {
  if (!file || !account) return;
  openDesk('imports', file);
}
$('upload').onclick = $('attach').onclick = () => $('picker').click();
$('picker').onchange = event => {
  upload(event.target.files[0]);
  event.target.value = '';
};
window.ondragover = event => {
  if (!event.dataTransfer.types.includes('Files')) return;
  event.preventDefault();
  document.body.classList.add('dragging');
};
window.ondragleave = event => {
  if (!event.relatedTarget) document.body.classList.remove('dragging');
};
window.ondrop = event => {
  event.preventDefault();
  document.body.classList.remove('dragging');
  if (event.dataTransfer.files.length !== 1) return notify('请一次上传一份文档。');
  upload(event.dataTransfer.files[0]);
};

function historyList() {
  $('history').replaceChildren();
  if (!conversations.length) $('history').append(element('p', '', '暂无对话'));
  for (const session of conversations) {
    const row = element('div', session === current ? 'history-item current' : 'history-item');
    const open = element('button', '', session.title);
    open.title = session.title;
    open.onclick = () => selectConversation(session);
    row.append(icon('bubble'), open, action('bin', '删除对话', async () => {
      if (controller && session === current) return notify('请先停止生成。');
      if (!confirm('删除这个对话的历史和任务进度？账户的累计用量和偏好将保留。')) return;
      try {
        if (session.id) await api('sessions/' + session.id, {method:'DELETE'});
      } catch (err) { return notify(err.message); }
      conversations.splice(conversations.indexOf(session), 1);
      if (session === current) switchTo();
      else historyList();
    }));
    $('history').append(row);
  }
}
function bottom() { feed.scrollTop = feed.scrollHeight; }
function switchTo(session) {
  if (controller) return notify('正在生成，请先停止或等待回复。');
  if (current) {
    current.draft = input.value;
    current.libraryOnly = libraryOnly;
    current.selectedDoc = selectedDoc;
    current.retrievalMode = $('chat-retrieval').value;
  }
  current = session || { messages: [], reports: [], options: {}, node: element('div', 'conversation') };
  if (typeof rememberSelection === 'function') rememberSelection(current.id);
  refreshMeter();
  $('title').textContent = current.title || '新对话';
  feed.replaceChildren(current.node);
  document.body.classList.toggle('talking', !!current.title);
  input.value = current.draft || '';
  $('chat-retrieval').value = current.retrievalMode || 'hybrid';
  syncChatRank();
  mode(!!current.libraryOnly, current.selectedDoc);
  closeDrawer();
  historyList();
  resize();
  bottom();
}
function resize() {
  input.style.height = 'auto';
  input.style.height = Math.min(170, input.scrollHeight) + 'px';
  $('send').disabled = !controller && !input.value.trim();
}
function busy(active) {
  $('send').title = active ? '停止生成' : '发送';
  $('send').setAttribute('aria-label', $('send').title);
  $('send').replaceChildren(icon(active ? 'stop' : 'up'));
  resize();
}
// Keep generated content as text. Only references to retrieved snippets become links.
function formatReply(answer, sources) {
  const raw = answer.textContent;
  answer.replaceChildren();
  for (const part of raw.split(/(\*\*[^*\n]+\*\*|\[\d{1,3}\])/g)) {
    if (part.startsWith('**') && part.endsWith('**') && part.length > 4) {
      answer.append(element('strong', '', part.slice(2, -2)));
    } else if (/^\[\d{1,3}\]$/.test(part)) {
      const target = sources[Number(part.slice(1,-1)) - 1];
      if (!target) continue;
      const cite = element('button', 'citation', part);
      cite.title = target.querySelector('summary').textContent;
      cite.onclick = () => {
        target.open = true;
        target.scrollIntoView({block:'nearest'});
      };
      answer.append(cite);
    } else {
      answer.append(part);
    }
  }
}
function renderReply(replay = false) {
  const node = element('article', 'reply');
  const mark = element('img');
  mark.src = '/mark.svg';
  mark.width = 30;
  mark.alt = '';
  const progress = element('p', 'progress', '正在连接');
  const answer = element('div', 'answer');
  const result = element('div', 'result');
  node.append(mark, element('span', 'who', '行知'), progress, answer, result);
  current.node.append(node);
  bottom();
  let done = false;
  let failed = false;
  let trace;
  let report;
  let memo;
  const steps = progressPanel(node);
  function update({ type, value }) {
    const atBottom = feed.scrollHeight - feed.clientHeight - feed.scrollTop < 90;
    if (type === 'session') {
      current.node.querySelector('.resume-banner')?.remove();
      current.revision = value.revision;
      current.id = value.id;
      rememberSelection(value.id);
    }
    if (['plan','route'].includes(type)) steps(type, value);
    if (type === 'notice') node.insertBefore(element('p','advice-hint',value),answer);
    if (type === 'card') node.append(evidenceCard(value));
    if (type === 'memory') node.append(memoryDetails(value));
    if (type === 'progress') progress.textContent = value;
    if (type === 'usage') report = value;
    if (type === 'memo') memo = value;
    if (type === 'retrieval') {
      trace = value;
      node.append(traceDetails(trace));
    }
    if (type === 'sources') node.append(...value.map((hit, i) => source(hit, i, trace)));
    if (type === 'token') {
      progress.textContent = '';
      answer.textContent += value;
    }
    if (type === 'budget') {
      progress.textContent = '';
      for (const line of value.split('\n')) {
        const part = line.startsWith('合计') ? 'strong' : 'span';
        result.append(element(part, '', line), '\n');
      }
    }
    if (type === 'error') {
      failed = true;
      node.append(element('p', 'error', value));
    }
    if (type === 'done') done = true;
    if (atBottom && !replay) bottom();
  }
  function finish() {
    progress.textContent = '';
    if (!done && !failed) update({type:'error', value:'连接已中断，请重试。'});
    formatReply(answer, node.querySelectorAll('.source'));
    const content = (answer.textContent + '\n' + result.textContent).trim();
    if (content) node.append(action('copy', '复制回答', async () => {
      try { await navigator.clipboard.writeText(content); notify('回答已复制'); }
      catch { notify('浏览器无法访问剪贴板，请手动复制。'); }
    }));
    if (report) {
      if (done && !failed) {
        if (memo) current.memo = memo;
        const skill = report.governance?.skill?.action;
        if (skill && skill !== 'none') {
          current.skillLoaded = true;
          current.options.reloadSkill = false;
        }
      }
      current.latestMemo = memo;
      current.reports.push(report);
      node.append(usageDetails(report, memo));
      refreshMeter();
    } else if (!replay) {
      node.append(element('small', 'usage-caption', '本轮未收到用量记录'));
    }
    return done && !failed ? content : '';
  }
  return { update, finish };
}
async function readEvents(stream, handle) {
  const reader = stream.pipeThrough(new TextDecoderStream()).getReader();
  let buffer = '';
  while (true) {
    const {value, done} = await reader.read();
    if (done) break;
    buffer += value;
    let end;
    while ((end = buffer.indexOf('\n\n')) >= 0) {
      const frame = buffer.slice(0, end);
      buffer = buffer.slice(end + 2);
      if (frame.startsWith('data: ')) handle(JSON.parse(frame.slice(6)));
    }
  }
}
async function ask() {
  if (controller) return controller.abort();
  const message = input.value.trim();
  if (!message) return;
  if (!account) return;
  controller = new AbortController();
  busy(true);
  if (!current.id) {
    try {
      const chat = await deskFetch('sessions','POST',{});
      current.id = chat.id;
      current.revision = chat.revision;
      rememberSelection(current.id);
    } catch (err) {
      controller = null;
      busy(false);
      return notify(err.message);
    }
  }
  if (!current.title) {
    current.title = message.slice(0, 44);
    conversations.unshift(current);
    $('title').textContent = current.title;
    document.body.classList.add('talking');
    historyList();
  }
  const body = JSON.stringify({
    message, mode: libraryOnly ? 'knowledge' : 'auto', documentId: selectedDoc?.id,
    retrievalMode: libraryOnly ? $('chat-retrieval').value : 'hybrid',
    rerank: libraryOnly && rankModel?.available ? $('chat-rerank').checked : undefined,
    conversationId: current.id, revision: current.revision,
    governance: {...current.options}
  });
  input.value = '';
  busy(true);
  current.node.append(element('p', 'question', message));
  const reply = renderReply();
  try {
    const res = await api('chat', {
      method: 'POST', headers: { 'Content-Type': 'application/json' }, body, signal: controller.signal
    });
    await readEvents(res.body, reply.update);
  } catch (err) {
    reply.update({ type: 'error', value: controller.signal.aborted ? '已停止生成' : err.message || '请求未完成，请检查本机服务并重试。' });
  } finally {
    const content = reply.finish();
    if (content) current.messages.push({role:'user', content:message}, {role:'assistant', content});
    controller = null;
    busy(false);
  }
}

function closeDrawer() { document.body.classList.remove('drawer'); }
$('backdrop').onclick = closeDrawer;
$('toggle').onclick = () => document.body.classList.toggle(mobile.matches ? 'drawer' : 'collapsed');
$('new').onclick = () => switchTo();
$('model').onclick = () => status(true);
$('token-meter').onclick = openUsage;
$('usage-close').onclick = () => $('usage-panel').close();
$('mode').onclick = () => { mode(!libraryOnly); input.focus(); };
$('chat-rerank').onchange = event => { current.rerank = event.target.checked; };
$('scope').onclick = () => { mode(true); input.focus(); };
$('composer').onsubmit = event => { event.preventDefault(); ask(); };
input.oninput = resize;
input.onkeydown = event => {
  if (event.key === 'Enter' && !event.shiftKey && !event.isComposing && event.keyCode !== 229) {
    event.preventDefault();
    if (!controller) ask();
  }
};
document.onkeydown = event => { if (event.key === 'Escape') closeDrawer(); };
const examples = {
  policy: '根据差旅管理办法，上海的酒店每晚最多能报销多少钱？超标怎么办？',
  cost: '出差 3 天 2 晚，往返高铁 1100 元，住宿每晚 420 元，每日补贴 100 元。请帮我计算单人总预算。',
  trip: '去杭州出差两天，第一天中午到杭州东站，下午在黄龙开会，次日傍晚返程。请简要安排交通、住宿区域和时间。'
};
for (const card of document.querySelectorAll('[data-example]')) {
  card.onclick = () => {
    mode(card.dataset.example === 'policy');
    input.value = examples[card.dataset.example];
    ask();
  };
}
