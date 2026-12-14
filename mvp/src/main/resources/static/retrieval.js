'use strict';

const lookup = $('lookup');
const results = $('results');
const query = $('query');
const collection = $('collection');
const demoName = '星桥会务手册（示例）.md';
const routeNames = {hybrid:'混合召回', bm25:'关键词', vector:'向量', none:'暂不可用'};
let route = 'hybrid';
let activeSearch;
let indexTimer;
let indexRequest = 0;
let previewRerank;

function syncPreviewRank() {
  const toggle = $('rerank');
  toggle.disabled = !rankModel?.available;
  toggle.checked = !toggle.disabled && (previewRerank ?? rankModel.defaultEnabled);
  toggle.nextElementSibling.textContent = rankModel?.message ? 'BGE 待恢复' :
    rankModel && toggle.disabled ? 'BGE 未安装' : 'BGE 重排';
  toggle.parentElement.title = toggle.disabled ? '安装本地重排模型后可用' :
    rankModel.message || rankModel.model + ' · ' + (rankModel.loaded ? '已加载' :
      rankModel.defaultEnabled ? '预热中' : '首次检索时加载') + ' · 最多重排前 12 个子段';
  if ($('rank-example')) $('rank-example').hidden = toggle.disabled;
}

function selectRoute(value) {
  route = value;
  for (const button of $('strategies').children) {
    button.setAttribute('aria-pressed', String(button.dataset.route === value));
  }
}

async function showIndexState() {
  clearTimeout(indexTimer);
  const request = ++indexRequest;
  const label = $('index-state');
  try {
    const data = await (await api('knowledge/index')).json();
    if (request !== indexRequest) return;
    rankModel = data.reranker;
    syncChatRank();
    if (!lookup.open) return;
    syncPreviewRank();
    const db = data.database;
    const remote = db?.backend === 'qdrant';
    const syncing = remote && db.state === 'syncing';
    const down = remote && db.state === 'degraded';
    label.title = data.message || db?.message || data.model + (data.dimensions ? ' · ' + data.dimensions + ' 维' : '');
    label.className = data.building || data.message || syncing || down ? 'pending' : '';
    label.textContent = data.building ? '向量化中 ' + data.processed + '/' + data.total :
      data.message ? '向量索引待恢复' : down ? 'Qdrant 待恢复' : syncing ? 'Qdrant 同步中' :
      remote ? 'Qdrant · ' + db.synced + '/' + data.total + ' 已同步' :
      data.total ? '本地向量 · ' + data.indexed + '/' + data.total : '等待添加文档';
    const warming = rankModel?.defaultEnabled && !rankModel.loaded && !rankModel.message;
    if (data.building || syncing || down || warming) indexTimer = setTimeout(showIndexState, down ? 5000 : 1200);
  } catch {
    if (request === indexRequest) label.textContent = '未获取索引状态';
  }
}

function recallSummary(recall, rerank, embeddingUsage) {
  const box = element('div', 'recall');
  if (recall.warning) {
    const note = recall.used === 'bm25' ? '本次已改用 BM25 关键词检索。' : '可切换到关键词检索。';
    box.append(element('p', 'recall-warning', recall.warning + note));
  }
  for (const warning of [recall.databaseWarning, rerank?.warning]) {
    if (warning) box.append(element('p', 'recall-warning', warning));
  }
  if (recall.used === 'none') return box;
  const metrics = element('div', 'routes');
  if (recall.used !== 'vector') metrics.append(element('span', 'word-tag', 'BM25 ' + recall.bm25Count));
  if (recall.used !== 'bm25') metrics.append(element('span', 'vector-tag', '向量 ' + recall.vectorCount));
  if (recall.used === 'hybrid') {
    metrics.append(element('small', '', '重合 ' + recall.overlap + ' · RRF k=' + recall.rrfK));
  }
  if (rerank?.applied) {
    const tag = element('span', 'rank-tag', 'BGE 重排 ' + rerank.count + ' · ' + (rerank.micros / 1000).toFixed(1) + ' ms');
    tag.title = rerank.model + ' · 对问题与候选子段逐对打分';
    metrics.append(tag);
  }
  box.append(metrics);
  if (recall.dimensions) {
    const backend = recall.vectorBackend === 'qdrant' ? 'Qdrant' : '本地向量';
    const info = backend + ' · ' + recall.model + ' · ' + recall.dimensions + ' 维 · 余弦阈值 ' + recall.vectorCutoff.toFixed(3);
    const measured = embeddingUsage?.length && embeddingUsage.every(call => call.inputTokens != null);
    const usage = measured ? ' · 查询 ' + tokenNumber(embeddingUsage.reduce((n, call) => n + call.inputTokens, 0)) + ' Token' : '';
    const note = element('p', 'model-note', info + usage);
    note.title = '取 ' + recall.minCosine + ' 与本轮最高相似度的 80% 中较大者';
    box.append(note);
  }
  return box;
}

function layerSummary(trace) {
  const panel = element('div', 'layer-summary');
  if (trace.recall) panel.append(recallSummary(trace.recall, trace.rerank, trace.embeddingUsage));
  if (trace.recall?.used === 'none') return panel;
  const cells = element('div', 'layer-cells');
  const shared = trace.cache === 'redis' ? 'Redis' : '进程内存';
  const persistent = trace.store === 'mysql' ? 'MySQL' : '本地文件';
  for (const [key, title, backend, count] of [
    ['L1', '本次复用', 'HashMap', trace.l1Hits],
    ['L2', '跨次命中', shared + ' · ' + trace.ttlSeconds + 's', trace.l2Hits],
    ['L3', '读取原文', persistent, trace.l3Reads]
  ]) {
    const cell = element('div', count ? 'layer used' : 'layer');
    cell.append(element('b', '', key), element('span', '', title), element('strong', '', count),
      element('small', '', backend));
    cells.append(cell);
  }
  panel.append(cells);
  if (trace.cacheUnavailable) {
    panel.append(element('p', 'error', 'Redis 暂不可用，本次查询已直接读取持久化存储。'));
  }
  if (trace.missing) panel.append(element('p', 'error', '有 ' + trace.missing + ' 个父段缺少原文，请重新上传文档。'));
  return panel;
}

function traceLabel(trace) {
  const routeName = trace.recall ? routeNames[trace.recall.used] + ' · ' : '';
  const sources = new Set(trace.matches.map(m => m.source)).size;
  const elapsed = (trace.micros / 1000).toFixed(2);
  return routeName + trace.matches.length + ' 个子段 · ' + sources + ' 个父段 · ' + elapsed + ' ms';
}

function traceDetails(trace) {
  const view = element('details', 'trace');
  const heading = element('summary', '', '检索详情 · ' + traceLabel(trace));
  view.append(heading, layerSummary(trace));
  view.open = !!(trace.cacheUnavailable || trace.missing > 0 || trace.recall?.warning ||
    trace.recall?.databaseWarning || trace.rerank?.warning);
  return view;
}

function labelVersion(detail) {
  const item = documents.find(d => d.id === detail.dataset.document);
  const badge = detail.querySelector('.version-state');
  if (!badge) return;
  badge.textContent = !item ? '已删除或无权限' : item.version !== detail.dataset.version ? '历史版本' : '';
}

function source(hit, index, trace) {
  const detail = element('details', 'source');
  const matches = trace?.matches.filter(m => m.source === index + 1) || [];
  const best = matches[0];
  const title = best ? '父段 ' + best.parent : '片段 ' + hit.section;
  detail.append(element('summary', '', '[' + (index + 1) + '] ' + hit.name + ' · ' + title));
  const context = element('p', 'passage', hit.text);
  if (best) {
    detail.dataset.document = hit.id;
    detail.dataset.version = best.version;
    detail.querySelector('summary').append(element('span', 'version-state'));
    labelVersion(detail);
    const choices = element('div', 'children');
    const note = element('div', 'source-note');
    const explain = match => {
      for (const candidate of choices.children) {
        candidate.setAttribute('aria-pressed', String(candidate.dataset.id === String(match.child)));
      }
      const ranks = element('div', 'routes');
      if (match.bm25Rank) ranks.append(element('span', 'word-tag', 'BM25 #' + match.bm25Rank + ' · ' + match.bm25Score.toFixed(3)));
      if (match.vectorRank) ranks.append(element('span', 'vector-tag', '向量 #' + match.vectorRank + ' · ' + match.cosine.toFixed(3)));
      if (match.rrfScore != null) ranks.append(element('small', '', 'RRF ' + match.rrfScore.toFixed(5)));
      if (match.rerankScore != null) {
        const tag = element('span', 'rank-tag', 'BGE #' + match.originalRank + ' → #' + match.finalRank +
          ' · ' + match.rerankScore.toFixed(3));
        tag.title = '子段重排前 → 重排后 · BGE 原始分数（越高越相关，不是概率）';
        ranks.append(tag);
      }
      const layer = ({ L1: '同次复用', L2: '跨次命中', L3: '读取原文' })[match.layer];
      note.replaceChildren(ranks, layer + (match.siblingCount > 1 ? ' · 高亮为命中的子段，其余为补全的上下文' : ''));
      context.replaceChildren(hit.text.slice(0, match.start),
        element('mark', '', hit.text.slice(match.start, match.end)), hit.text.slice(match.end));
      context.scrollTop = Math.max(0, context.querySelector('mark').offsetTop - 65);
    };
    for (const match of matches) {
      const choice = element('button', '', '子段 ' + match.siblingIndex + '/' + match.siblingCount + ' · ' + match.layer);
      choice.dataset.id = match.child;
      choice.onclick = () => explain(match);
      choices.append(choice);
    }
    note.title = '内容版本 ' + best.version.slice(0, 12);
    detail.append(choices, note);
    explain(best);
    detail.addEventListener('toggle', () => {
      if (detail.open) context.scrollTop = Math.max(0, context.querySelector('mark').offsetTop - 65);
    });
  }
  detail.append(context);
  return detail;
}

function populateCollection(docId) {
  collection.replaceChildren(new Option('全部文档', ''));
  for (const doc of documents) collection.add(new Option(doc.name, doc.id));
  collection.value = docId || '';
}

function exampleButton(name, path, sample, existingLabel, newLabel, configure) {
  const demo = documents.find(doc => doc.name === name);
  const tryDemo = element('button', '', demo ? existingLabel : newLabel);
  tryDemo.onclick = async () => {
    tryDemo.disabled = true;
    try {
      let doc = demo;
      if (!doc) {
        const response = await fetch(path);
        if (!response.ok) throw Error('无法读取示例文档。');
        doc = await saveDocument(new File([await response.blob()], name, {type:'text/markdown'}));
      }
      if (!lookup.open || !tryDemo.isConnected) return;
      populateCollection(doc.id);
      query.value = sample;
      configure?.();
      showIndexState();
      await performSearch();
    } catch (err) {
      if (tryDemo.isConnected) results.replaceChildren(element('p', 'error', err.message));
    }
  };
  return tryDemo;
}

function intro() {
  results.replaceChildren();
  const card = element('div', 'search-intro');
  const tryDemo = exampleButton(demoName, '/meeting-example.md', '星桥会务', '检索星桥会务示例', '添加示例并检索');
  tryDemo.id = 'cache-demo';
  card.append(icon('layers'), element('b', '', '查看父段回溯'),
    element('p', '', '检索星桥会务手册，看两个子段如何合并。30 秒内再查，观察 L2 命中。'),
    tryDemo);
  const examples = element('div', 'search-examples');
  examples.append(card);
  const semantic = element('div', 'search-intro semantic');
  const sample = '在魔都住一宿最多能花几块钱？';
  const trySemantic = exampleButton('差旅管理办法（示例）.md', '/example.md', sample, '试试语义检索', '添加示例制度并检索');
  trySemantic.id = 'semantic-demo';
  semantic.append(icon('search'), element('b', '', '换个说法找原文'),
    element('p', '', '“' + sample + '”切换关键词和向量，比较检索结果。'), trySemantic);
  examples.append(semantic);
  const rank = element('div', 'search-intro rank-card');
  rank.id = 'rank-example';
  rank.hidden = !rankModel?.available;
  const rankQuestion = '订了超过标准的上海酒店，报销时要附上什么？';
  const tryRank = exampleButton('差旅管理办法（示例）.md', '/example.md', rankQuestion,
    '试试 BGE 重排', '添加示例并重排', () => {
      selectRoute('hybrid');
      previewRerank = true;
      syncPreviewRank();
    });
  tryRank.id = 'rank-demo';
  rank.append(icon('rank'), element('b', '', '比较重排名次'),
    element('p', '', '“' + rankQuestion + '”切换重排，看首条变化。'), tryRank);
  examples.append(rank);
  results.append(examples);
}

function openLookup(docId) {
  closeDrawer();
  populateCollection(docId || selectedDoc?.id);
  selectRoute(libraryOnly ? $('chat-retrieval').value : 'hybrid');
  previewRerank = libraryOnly ? current.rerank : undefined;
  query.value = input.value.trim();
  $('use-query').disabled = !query.value;
  intro();
  syncPreviewRank();
  lookup.showModal();
  showIndexState();
  query.focus();
}

function cancelSearch() {
  activeSearch?.abort();
  activeSearch = null;
  $('search-btn').disabled = false;
  $('search-btn').textContent = '检索';
}

async function performSearch() {
  if (!query.value.trim()) { query.focus(); return; }
  cancelSearch();
  const operation = new AbortController();
  activeSearch = operation;
  $('search-btn').disabled = true;
  $('search-btn').textContent = '检索中';
  const progress = $('rerank').checked ? '正在检索并用 BGE 重排…' :
    route === 'bm25' ? '正在匹配关键词…' : '正在核对向量索引并检索…';
  results.replaceChildren(element('p', 'match-count', progress));
  $('use-query').disabled = false;
  try {
    const data = await (await api('knowledge/search', {
      method: 'POST', headers: {'Content-Type':'application/json'}, signal: operation.signal,
      body: JSON.stringify({query:query.value.trim(), documentId:collection.value || null, retrievalMode:route,
        rerank: rankModel?.available ? $('rerank').checked : undefined})
    })).json();
    if (operation.signal.aborted) return;
    results.replaceChildren(element('p', 'match-count', traceLabel(data.trace)), layerSummary(data.trace));
    if (!data.hits.length && data.trace.recall?.used !== 'none') {
      const hint = route === 'bm25' ? '关键词没有匹配到原文，可切换到向量或混合召回。' :
        '没有找到匹配的原文，试试文档中的具体词语或修改检索范围。';
      results.append(element('p', 'no-results', hint));
    }
    data.hits.forEach((hit, i) => {
      const passage = source(hit, i, data.trace);
      passage.open = i === 0;
      results.append(passage);
    });
    results.scrollTop = 0;
    $('search-btn').textContent = '再次检索';
  } catch (err) {
    if (!operation.signal.aborted) {
      results.replaceChildren(element('p', 'error', err.message));
      $('search-btn').textContent = '检索';
    }
  } finally {
    if (activeSearch === operation) {
      activeSearch = null;
      $('search-btn').disabled = false;
      showIndexState();
    }
  }
}

$('preview').onclick = () => openLookup();
$('dismiss').onclick = () => lookup.close();
lookup.onclose = () => {
  cancelSearch();
  clearTimeout(indexTimer);
  indexRequest++;
};
for (const button of $('strategies').children) {
  button.onclick = () => {
    if (button.dataset.route === route) return;
    selectRoute(button.dataset.route);
    if (query.value.trim()) performSearch();
  };
}
$('search-form').onsubmit = event => { event.preventDefault(); performSearch(); };
$('rerank').onchange = () => {
  previewRerank = $('rerank').checked;
  if (query.value.trim()) performSearch();
};
query.oninput = collection.onchange = () => {
  cancelSearch();
  $('use-query').disabled = !query.value.trim();
  if (!results.querySelector('.search-intro')) intro();
};
$('use-query').onclick = () => {
  if (!query.value.trim()) return;
  mode(true, documents.find(doc => doc.id === collection.value));
  $('chat-retrieval').value = route;
  current.rerank = previewRerank;
  syncChatRank();
  input.value = query.value.trim();
  lookup.close();
  resize();
  input.focus();
};
