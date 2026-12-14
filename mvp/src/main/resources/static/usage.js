'use strict';

const tokenNumber = n => n == null ? '未报告' : n.toLocaleString('zh-CN');
const durationLabel = ms => ms == null ? '未报告' : ms >= 1000 ? (ms / 1000).toFixed(2) + ' s' : Math.round(ms) + ' ms';
const stageLabel = {chat:'回答', followup:'工具返回后回答', summary:'历史摘要', route:'意图分类', embedding:'查询向量', index:'文档向量'};

function combineUsage(reports, type) {
  const totals = {calls:0, totalTokens:0, inputTokens:0, outputTokens:0, cachedTokens:0, cacheReports:0, incomplete:0};
  for (const report of reports) {
    for (const key in totals) totals[key] += report[type][key];
  }
  return totals;
}

function measuredTotal(t) {
  if (t.incomplete && !t.totalTokens) return '未报告';
  return (t.incomplete ? '≥ ' : '') + tokenNumber(t.totalTokens);
}

function refreshMeter() {
  const total = combineUsage(current.reports, 'chat');
  const label = current.reports.length ? measuredTotal(total) + ' Token' : 'Token 用量';
  $('token-meter').querySelector('span').textContent = label;
  $('token-meter').title = '本次对话 · ' + label + ' · 点击查看明细';
}

function breakdown(t) {
  const box = element('div', 'usage-split');
  const input = t.totalTokens ? 100 * t.inputTokens / t.totalTokens : 0;
  const bar = element('div', 'usage-bar');
  bar.style.setProperty('--input', input + '%');
  const missing = t.incomplete ? '已知' : '';
  const cached = !t.cacheReports ? '未报告' : tokenNumber(t.cachedTokens) +
    (t.cacheReports < t.calls ? '（部分）' : '');
  for (const [title, value] of [[missing + '输入', tokenNumber(t.inputTokens)], [missing + '输出', tokenNumber(t.outputTokens)],
                                ['其中缓存读取', t.calls ? cached : '—']]) {
    const cell = element('div');
    cell.append(element('small', '', title), element('b', '', value));
    box.append(cell);
  }
  if (t.totalTokens) box.append(bar);
  if (t.incomplete) box.append(element('p', 'usage-caption', t.incomplete + ' 次调用计数不完整，合计仅包含已上报的用量。'));
  return box;
}

function callRow(call) {
  const row = element('div', 'usage-call');
  const chat = call.stage !== 'embedding' && call.stage !== 'index';
  const details = ['输入 ' + tokenNumber(call.inputTokens)];
  if (chat) {
    details.push('输出 ' + tokenNumber(call.outputTokens), '缓存读取 ' + tokenNumber(call.cachedTokens));
    if (call.firstTokenMs != null) details.push('首字 ' + durationLabel(call.firstTokenMs));
    if (call.promptMs != null) details.push('处理输入 ' + durationLabel(call.promptMs));
    if (call.generationMs != null) details.push('生成 ' + durationLabel(call.generationMs));
    if (call.tokensPerSecond != null) details.push(call.tokensPerSecond.toFixed(1) + ' token/s');
  }
  const title = element('div', 'usage-line');
  title.append(element('b', '', stageLabel[call.stage] || call.stage),
    element('span', '', call.model), element('span', '', call.completed ? durationLabel(call.totalMs) : '未完成'));
  row.append(title, element('small', '', details.join(' · ')));
  return row;
}

function usageDetails(report, memo) {
  const box = element('details', 'token-details');
  const t = report.chat;
  const extras = [];
  if (t.calls) extras.push(t.calls + ' 次生成');
  if (report.embeddings.calls) extras.push('向量 ' + measuredTotal(report.embeddings));
  if (!t.calls) extras.push('未调用聊天模型');
  const label = element('summary', '', '对话 ' + measuredTotal(t) + ' Token · ' + extras.join(' · '));
  box.append(label);
  if (t.calls) box.append(breakdown(t));
  for (const call of report.calls) box.append(callRow(call));
  if (!report.calls.length) box.append(element('p', 'usage-caption', '本轮由本地程序直接返回结果。'));
  if (report.governance && (report.governance.stablePrefix || report.governance.tools.before || report.governance.warnings.length)) box.append(governanceDetails(report, memo));
  return box;
}

function usageLine(label, text) {
  const line = element('div', 'usage-line');
  line.append(element('span', '', label), element('b', '', text));
  return line;
}

async function openUsage() {
  configureGovernance();
  $('quota').hidden = !current.id;
  $('budget-limit').value = current.budget || 0;
  $('quota').querySelector('.quota-note').textContent = '';
  const chat = combineUsage(current.reports, 'chat');
  const vector = combineUsage(current.reports, 'embeddings');
  const panel = $('usage-panel');
  const scope = $('conversation-usage');
  const count = current.reports.length;
  const stats = $('service-usage');
  scope.replaceChildren(element('h3', '', '当前对话'),
    usageLine(count + ' 轮 · ' + chat.calls + ' 次生成', measuredTotal(chat) + ' Token'), breakdown(chat),
    usageLine('查询向量', measuredTotal(vector) + ' Token'));
  if (count) {
    const latest = usageDetails(current.reports.at(-1), current.latestMemo);
    latest.querySelector('summary').textContent = '最近一轮明细';
    scope.append(latest);
  } else {
    scope.append(element('p', 'usage-caption', '发送问题后，可在回答下方展开每一轮的用量与治理详情。'));
  }
  stats.replaceChildren(element('p', 'usage-caption', '正在读取服务用量…'));
  panel.showModal();
  try {
    const summary = await (await api('usage')).json();
    const start = new Date(summary.since).toLocaleString('zh-CN', {hour12:false});
    stats.replaceChildren(element('h3', '', account.admin ? '本机服务累计' : '本账号本次运行用量'), element('p', 'usage-caption', '自 ' + start + ' 启动以来，涵盖对话和检索预览'));
    for (const [name, key] of [['对话生成（含摘要）','chat'], ['其中自动摘要','summaries'], ['查询向量','embeddings'], ['文档索引','indexing']]) {
      const t = summary[key];
      const note = t.incomplete ? ' · ' + t.incomplete + ' 次计数不完整' : '';
      stats.append(usageLine(name, t.calls + ' 次 · ' + measuredTotal(t) + ' Token' + note));
    }
  } catch {
    stats.replaceChildren(element('p', 'error', '暂时无法读取本机累计用量。'));
  }
}

function governanceDetails(report, memo) {
  const g = report.governance;
  const box = element('div', 'policy-list');
  const stages = {
    none:'本轮未用', loaded:'首次载入', retained:'保留全文', folded:'已折叠', reloaded:'已重载',
    unchanged:'保留原文', compacted:'已精简', disabled:'已关闭', created:'已摘要', reused:'复用摘要',
    updated:'已更新', discarded:'未采用', failed:'已回退', window:'保留最近消息'
  };
  const main = report.calls.filter(c => c.stage === 'chat' || c.stage === 'followup');
  const reported = main.filter(c => c.cachedTokens != null);
  const read = reported.reduce((sum,c) => sum + c.cachedTokens, 0);
  const cache = !reported.length ? '缓存未报告' :
    '缓存读取 ' + tokenNumber(read) + (reported.length < main.length ? '（部分）' : '');
  function difference(before, after) {
    const pct = Math.round(100 * (1 - after / before));
    return tokenNumber(before) + ' → ' + tokenNumber(after) + (pct > 0 ? ' (−' + pct + '%)' : '');
  }
  const before = g.skill.before + g.tools.before + g.history.before;
  const after = g.skill.after + g.tools.after + g.history.after;
  if (before > after) box.append(usageLine('P1–P3 文本估算', difference(before, after)));
  box.append(usageLine('P0 · 固定前缀', g.stablePrefix ? cache : '未调用回答模型'));
  for (const [label, change] of [['P1 · 行程指南',g.skill],['P2 · 工具结果',g.tools],['P3 · 旧对话',g.history]]) {
    let state = stages[change.action] || change.action;
    if (change.before !== change.after) {
      state += '  ' + difference(change.before, change.after);
    } else if (change.before) state += ' · ' + tokenNumber(change.before);
    const line = usageLine(label, state);
    if (change.before > change.after) line.classList.add('reduced');
    box.append(line);
  }
  const summary = report.calls.find(c => c.stage === 'summary');
  if (summary) {
    const total = summary.inputTokens == null || summary.outputTokens == null ? '计数不完整' :
      tokenNumber(summary.inputTokens + summary.outputTokens) + ' Token';
    box.append(usageLine('摘要开销（已计入本轮）', total));
  }
  if (g.protectedFacts) box.append(element('p', 'usage-caption', '单独保留了 ' + g.protectedFacts + ' 条用户原话。'));
  if (memo) {
    const inspect = element('details', 'memo');
    inspect.append(element('summary', '', '查看本轮生成的摘要'), element('p', '', memo.text));
    box.append(inspect);
  }
  for (const msg of g.warnings) box.append(element('p', 'recall-warning', msg));
  const mode = g.estimator === 'heuristic' ? '按字符规则估算' : '用 Qwen3.5 分词器估算';
  box.append(element('p', 'usage-caption', 'P0 显示回答调用中所有缓存读取量。P1–P3 ' + mode +
    '各段文本长度，不含模板、工具定义和摘要调用。实际用量见上方明细。'));
  return box;
}

function configureGovernance() {
  const opts = current.options;
  $('reload-row').hidden = !current.skillLoaded;
  const threshold = $('summary-threshold');
  threshold.value = opts.threshold || '';
  threshold.onchange = () => { opts.threshold = threshold.value ? Number(threshold.value) : undefined; };
  for (const [id, key] of [['fold-skills','foldSkills'], ['compact-tools','compactTools'],
                            ['auto-summary','autoSummary'], ['reload-skill','reloadSkill']]) {
    const input = $(id);
    input.checked = opts[key] ?? (key !== 'reloadSkill');
    input.onchange = () => {
      opts[key] = input.checked;
      threshold.disabled = !$('auto-summary').checked;
    };
  }
  threshold.disabled = !$('auto-summary').checked;
}
