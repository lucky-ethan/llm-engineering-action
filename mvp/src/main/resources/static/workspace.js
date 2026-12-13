'use strict';

const desk = $('desk');
const mainPanel = $('desk-main');
let account = null;
let tabTicket = 0;
let loadingSession = false;
let registration = false;
let firstRun = false;
let systemView = false;
let draftUpload;
let importTimer;
const sheet = (text,cls='') => element('p',cls,text);
function button(text, handler, style='soft') {
  const b = element('button',style,text);
  b.type='button';
  b.onclick=async () => {
    b.disabled=true;
    try {await handler();} catch(err) {deskNote(err.message,true);}
    finally {b.disabled=false;}
  };
  return b;
}

async function deskFetch(path,method='GET',value) {
  const args={method};
  if (value !== undefined) {
    args.headers={'Content-Type':'application/json'};
    args.body=JSON.stringify(value);
  }
  const res=await api(path,args);
  const body=await res.text();
  return body ? JSON.parse(body) : null;
}

function promptLogin(register, initial, message='') {
  registration=register;
  firstRun=initial;
  $('auth-title').textContent=initial?'创建工作区管理员':register?'创建本机账号':'登录行知';
  $('auth-note').textContent=initial?'首个账号可管理部门、审核示例申请和配置服务。请妥善保存密码。':
    register?'新账号拥有独立的会话、长期偏好和示例订单。':'登录后可接着上次的对话，查看个人订单和资料。';
  $('auth-submit').textContent=register?'创建并进入':'进入工作区';
  $('auth-switch').hidden=initial;
  $('auth-switch').textContent=register?'已有账号，去登录':'还没有账号？创建账号';
  $('login-password').autocomplete=register?'new-password':'current-password';
  $('login-password').value='';
  $('auth-error').textContent=message;
  $('auth').hidden=false;
  document.body.classList.remove('booting');
  document.body.classList.add('locked');
  $('login-name').focus();
}
$('auth-switch').onclick=()=>promptLogin(!registration,firstRun);
$('auth-form').onsubmit=async event=>{
  event.preventDefault();
  $('auth-submit').disabled=true;
  try {
    await deskFetch('auth/'+(registration?'register':'login'),'POST',{
      name:$('login-name').value.trim(),password:$('login-password').value});
    location.reload();
  } catch(err) {
    $('auth-error').textContent=err.message;
    $('login-password').select();
  } finally {$('auth-submit').disabled=false;}
};

function rememberSelection(id) {
  if (!account) return;
  try {sessionStorage.setItem('desk-session-'+account.id,id || '');} catch {}
}
async function selectConversation(session) {
  if (controller || loadingSession) return notify('请等待当前操作完成。');
  loadingSession=true;
  const previous=current;
  try {
    const snapshot=await deskFetch('sessions/'+session.id);
    if (current!==previous || controller) return;
    const data=snapshot.session, settings=data.settings;
    const draft=session.draft || '';
    const doc=documents.find(item=>item.id===settings.documentId);
    if (session===current) current=null;
    Object.assign(session, {title:data.title, revision:data.revision, budget:settings.budget || 0, draft,
      libraryOnly:settings.mode==='knowledge',selectedDoc:doc,rerank:settings.rerank,retrievalMode:settings.retrievalMode || 'hybrid',
      options:settings.governance || {}, node:element('div','conversation'), reports:[], messages:[], skillLoaded:false});
    switchTo(session);
    for (const entry of snapshot.turns) {
      session.node.append(element('p','question',entry.message));
      const reply=renderReply(true);
      for (const frame of entry.frames) reply.update(frame);
      if (entry.phase==='running' || entry.phase==='interrupted') {
        reply.update({type:'error',value:entry.phase==='running'?'请求处理中，稍后重新打开此对话。':'上次执行中断，可以发送“继续”恢复。'});
      }
      reply.update({type:'done',value:true});
      const answer=reply.finish();
      if (answer) session.messages.push({role:'user',content:entry.message},{role:'assistant',content:answer});
    }
    if (snapshot.notebook && snapshot.notebook.state!=='done') {
      const pending=element('section','resume-banner');
      pending.append(sheet(snapshot.notebook.next || '上次任务尚未完成。'));
      if (!data.active) pending.append(button('继续任务',()=>{mode(false);input.value='继续';return ask();}));
      session.node.append(pending);
    }
    if (settings.documentId && !doc) {
      notify('原文档已删除或不再共享，请重新选择检索范围。');
    }
    refreshMeter();bottom();
  } catch(err) {notify(err.message);}
  finally {loadingSession=false;}
}

async function initialize() {
  try {
    const me=await deskFetch('auth/me');
    if (!me.account) return promptLogin(me.firstRun,me.firstRun);
    account=me.account;
    $('display-name').textContent=account.name;
    $('display-team').textContent=[account.admin?'管理员':'成员',account.department || '个人空间'].join(' · ');
    $('avatar').textContent=account.name.charAt(0).toUpperCase();
    $('auth').hidden=true;
    document.body.classList.remove('booting','locked');
    let remembered;
    try {remembered=sessionStorage.getItem('desk-session-'+account.id);} catch {}
    switchTo();
    status();
    showIndexState();
    const [sessions]=await Promise.all([deskFetch('sessions'),refreshDocs()]);
    for (const session of sessions) {
      conversations.push({id:session.id,title:session.title,revision:session.revision,node:element('div','conversation')});
    }
    historyList();
    const selected=conversations.find(s=>s.id===remembered);
    if (selected && !current.title) await selectConversation(selected);
  } catch(err) {
    if (account) notify(err.message);
    else promptLogin(false,false,'未连接工作区，请确认本机服务已启动。');
  }
}

function progressPanel(node) {
  const detail=element('details','run-steps');
  const summary=element('summary');
  const info=element('div');
  const list=element('ol');
  let label='';
  let opened=false;
  detail.append(summary,info,list);
  return (type,value)=>{
    if (detail.parentNode!==node) node.append(detail);
    if (type==='route') {
      label=({resume:'续接任务',manual:'指定知识库',L1:'规则识别',L2:'向量识别',L3:'模型识别','L0 → L3':'复合意图'})[value.layer] || '任务识别';
      const layer=value.layer==='manual'||value.layer==='resume'?'':value.layer+' · ';
      info.append(sheet(layer+label+' · '+value.millis+' ms'+(value.confidence!=null?' · 相似度 '+value.confidence.toFixed(3):'')));
      if (value.rewrite) info.append(sheet('检索改写  '+value.rewrite));
      if (value.fallback) info.append(sheet(value.fallback,'recall-warning'));
      summary.textContent=label;
      return;
    }
    const state={running:'处理中',done:'已完成',pending:'待执行',waiting:'待补充',failed:'待重试'};
    const count=value.steps.filter(s=>s.state==='done').length;
    summary.textContent=label+' · '+(value.steps.length>1?'任务进度 '+count+'/'+value.steps.length:value.steps[0]?.label)+' · '+state[value.state];
    list.replaceChildren();
    for(const step of value.steps) {
      const row=element('li',step.state);
      row.append(element('span','',step.label),element('small','',state[step.state]+(step.elapsedMs?' · '+durationLabel(step.elapsedMs):'')));
      if (step.detail && step.state!=='done') row.append(sheet(step.detail));
      list.append(row);
    }
    if (!opened && (value.steps.length>1 || ['waiting','failed'].includes(value.state))) {
      detail.open=true;opened=true;
    }
  };
}

function tableView(columns,rows) {
  const wrap=element('div','data-scroll');
  const table=element('table','data-grid');
  const head=table.createTHead().insertRow();
  for(const title of columns) head.append(element('th','',title));
  const body=table.createTBody();
  for (const row of rows) {
    const tr=body.insertRow();
    for(const item of row) {
      const td=tr.insertCell();
      if (item instanceof Node) td.append(item);
      else td.textContent=String(item ?? '—');
    }
  }
  wrap.append(table);
  return wrap;
}

function evidenceCard(card) {
  const article=element('section','evidence'+(card.degraded?' degraded':''));
  const head=element('div','row-between');
  head.append(element('b','',card.title),element('span','badge',({sql:'SQL',graph:'Neo4j',workflow:'订单',mcp:'MCP'})[card.source] || '数据'));
  article.append(head,sheet(card.summary,'dim'));
  if(card.rows.length) article.append(tableView(card.columns,card.rows));
  if(card.query) {
    const code=element('details','query-text');
    code.append(element('summary','',card.source==='mcp'?'查看工具':'查看参数化查询'),element('pre','',card.query));
    article.append(code);
  }
  if(['workflow','sql'].includes(card.source)) article.append(button('打开差旅工作台',()=>openDesk('orders'),'link-button'));
  return article;
}
function memoryDetails(items) {
  const info=element('details','run-steps');
  info.append(element('summary','','长期偏好 · '+items.length+' 条'));
  for (const item of items) info.append(sheet(item.category+' · '+item.text));
  info.append(button('管理偏好',()=>openDesk('memory'),'link-button'));
  return info;
}

const deskTabs={orders:'差旅订单',memory:'长期偏好',imports:'资料与导入',stats:'用量趋势',ops:'运行状态',account:'账号权限'};
function deskNote(message,bad=false) {
  if (!desk.open) return notify(message);
  $('desk-message').hidden=false;
  $('desk-message').textContent=message;
  $('desk-message').classList.toggle('bad',bad);
}
function group(title,subtitle) {
  const box=element('section','panel-block');
  box.append(element('h3','',title));
  if (subtitle) box.append(sheet(subtitle,'dim'));
  return box;
}
function field(label,control) {
  const wrap=element('label','desk-field');
  wrap.append(element('span','',label),control);
  return wrap;
}
function textField(id,placeholder,options={}) {
  const control=element('input');
  Object.assign(control,{id,placeholder,required:true,...options});
  return control;
}
function choice(id,options,value) {
  const select=element('select');
  if(id) select.id=id;
  for(const item of options) {
    const [key,name]=Array.isArray(item)?item:[item,item];
    select.add(new Option(name,key,false,key===value));
  }
  return select;
}
function formOf(title,controls,submit) {
  const form=element('form','desk-form');
  const action=element('button','primary',title);
  action.type='submit';
  form.append(...controls,action);
  form.onsubmit=async evt=>{
    evt.preventDefault();action.disabled=true;
    try{ await submit(); }
    catch(err) {deskNote(err.message,true);}
    finally {action.disabled=false;}
  };
  return form;
}
function rowGroup(...children) {
  const row=element('div','panel-buttons');
  row.append(...children);
  return row;
}
async function openDesk(tab='orders',file) {
  if (!account) return;
  if (file instanceof File) draftUpload=file;
  importDisplay=null;
  closeDrawer();
  const ticket=++tabTicket;
  $('desk-message').hidden=true;
  $('desk-sub').textContent=account.name+' · '+(account.department || '本机工作区');
  const nav=$('desk-nav');
  nav.replaceChildren();
  for(const [key,name] of Object.entries(deskTabs)) {
    if (!account.admin && key==='ops') continue;
    const link=button(name,()=>openDesk(key),'desk-tab');
    link.dataset.tab=key;
    link.setAttribute('aria-pressed',String(tab===key));
    nav.append(link);
  }
  if(!desk.open) desk.showModal();
  nav.querySelector('[aria-pressed=true]')?.scrollIntoView({block:'nearest',inline:'nearest'});
  mainPanel.replaceChildren(sheet('正在读取…','dim'));
  mainPanel.scrollTop=0;
  try {
    const content=await ({orders:orderPanel,memory:memoryPanel,imports:importPanel,stats:statsPanel,ops:opsPanel,account:accountPanel})[tab](ticket);
    if(ticket===tabTicket && desk.open) mainPanel.replaceChildren(...content);
  } catch(err) {
    if (ticket===tabTicket) mainPanel.replaceChildren(sheet(err.message,'error'),button('重试',()=>openDesk(tab)));
  }
}
$('desk-open').onclick=()=>openDesk();
$('identity').onclick=()=>openDesk('account');
$('desk-close').onclick=()=>desk.close();
desk.onclose=()=>{++tabTicket;importDisplay=null;};
$('see-insights').onclick=()=>{$('usage-panel').close();openDesk('stats');};
$('quota').onsubmit=async event=>{
  event.preventDefault();
  const hint=$('quota').querySelector('.quota-note');
  try {
    if (!current.id || controller) return void (hint.textContent='请等待本轮完成。');
    const data=await deskFetch('sessions/'+current.id,'PUT',{budget:Number($('budget-limit').value)});
    current.budget=data.settings.budget;
    current.revision=data.revision;
    hint.textContent='对话预算已保存。';
  } catch(err) {hint.textContent=err.message;}
};
for(const b of document.querySelectorAll('[data-ask]')) b.onclick=()=>{
  if (controller) return;
  input.value=b.dataset.ask;
  mode(false);resize();input.focus();
};

const money=n=>'¥'+Number(n).toLocaleString('zh-CN',{maximumFractionDigits:2,minimumFractionDigits:2});
const dayString=()=>new Date().toLocaleDateString('sv-SE',{timeZone:'Asia/Shanghai'});
async function orderPanel() {
  const [orders,waiting]=await Promise.all([deskFetch('trips'), account.admin?deskFetch('trips?review=true'):[]]);
  const create=group('新建差旅申请','本机演示数据。审批、预订和报销只改变本地记录，不会出票、扣款或发送申请。');
  const city=textField('trip-city','杭州',{maxLength:24});
  const kind=choice('trip-kind',['酒店','高铁','机票','用车','出差'],'酒店');
  const price=textField('trip-cost','0.00',{type:'number',step:'0.01',min:0,max:1000000});
  const date=textField('trip-date','',{type:'date',value:dayString()});
  const memo=textField('trip-note','会议或事由',{maxLength:240,required:false});
  create.append(formOf('提交申请',[field('目的地',city),field('类型',kind),field('金额（元）',price),field('出行日',date),field('备注',memo)],async ()=>{
    if(!confirm('将这笔模拟差旅申请提交给工作区管理员审核？')) return;
    await deskFetch('trips','POST',{city:city.value,kind:kind.value,date:date.value,amount:Number(price.value),note:memo.value});
    await openDesk('orders');deskNote('已提交本地申请。');
  }));
  function show(items,review) {
    const title=review?'审批待办':'我的订单';
    const block=group(title+' · '+items.length);
    if(!items.length) block.append(sheet('暂时没有记录。','dim'));
    for (const item of items) {
      const row=element('div','order-item');
      const info=element('div');
      info.append(element('b','',item.city+' · '+item.kind+'　'+money(item.amount)),
        sheet([review?item.requester:'',item.id,item.date,item.note].filter(Boolean).join(' · '),'dim'));
      let options=review?({'待审批':[['批准','approve'],['驳回','reject']],'报销中':[['完成报销','settle']]})[item.status]:
        ({'待审批':[['取消','cancel']],'已批准':[['确认模拟预订','book'],['取消','cancel']],
          '已预订':[['提交报销','reimburse'],['取消预订','cancel']]})[item.status];
      const actions=rowGroup(element('span','badge',item.status));
      for (const [label,op] of options || []) {
        actions.append(button(label,async()=>{
          if (!confirm('确认对 '+item.id+' 执行“'+label+'”？仅修改本地演示状态。')) return;
          await deskFetch('trips/'+item.id+'/actions','POST',{action:op});
          await openDesk('orders');deskNote('处理完成。');
        },op==='cancel'||op==='reject'?'link-button caution':'soft'));
      }
      row.append(info,actions);block.append(row);
    }
    return block;
  }
  return [create,...(waiting.length?[show(waiting,true)]:[]),show(orders,false)];
}

async function memoryPanel() {
  const [list,learning]=await Promise.all([deskFetch('memories'),deskFetch('memories/learning')]);
  const editor=group('跨对话偏好','主动保存或说“记住……”可立即写入。同名类别会覆盖旧内容。不要存入密码、证件和支付信息。');
  const toggle=textField('learn-habits','',{type:'checkbox',required:false,checked:learning.enabled});
  const recurring=element('label','learn-option');
  recurring.append(toggle,element('span','','自动记住重复三次的出行偏好，如“我不坐红眼航班”。只识别常见的独立陈述，不覆盖已有类别。'));
  toggle.onchange=async()=>{
    toggle.disabled=true;
    try {
      await deskFetch('memories/learning','PUT',{enabled:toggle.checked});
      deskNote(toggle.checked?'已开启，从现在重新计数。':'已关闭重复偏好记忆。已有偏好可在下方单独删除。');
    } catch(err) {toggle.checked=!toggle.checked;deskNote(err.message,true);}
    finally {toggle.disabled=false;}
  };
  editor.append(recurring);
  const category=textField('memory-category','如 交通',{maxLength:22});
  const text=textField('memory-text','如 不坐红眼航班，优先选高铁',{maxLength:350});
  const form=formOf('保存偏好',[field('类别',category),field('内容',text)],async()=>{
    if (list.some(entry=>entry.category===category.value.trim()) && !confirm('替换此类别的已有偏好？')) return;
    await deskFetch('memories','POST',{category:category.value.trim(),text:text.value.trim()});
    await openDesk('memory');deskNote('已保存，相关的行程问题会自动参考。');
  });
  form.classList.add('memory-form');
  editor.append(form);
  const saved=group('已保存 · '+list.length);
  if (!list.length) saved.append(sheet('还没有偏好。你也可以在对话中说“记住我喜欢靠窗座位”。','dim'));
  for (const entry of list) {
    const row=element('div','order-item');
    const info=element('div');
    info.append(element('b','',entry.category),sheet(entry.text),sheet(entry.indexed?'支持向量检索':'按类别检索','dim'));
    row.append(info,rowGroup(button('编辑',()=>{
      category.value=entry.category;text.value=entry.text;text.focus();
    }),button('删除',async()=>{
      if(!confirm('删除这条偏好？已生成的历史回答会保留。')) return;
      await deskFetch('memories/'+entry.id,'DELETE');
      await openDesk('memory');
    },'link-button caution')));
    saved.append(row);
  }
  return [editor,saved];
}

const visibilityNames={private:'仅自己',department:'同部门',all:'工作区全员'};
function scopeField(value='private') {
  const choices=Object.entries(visibilityNames).filter(([key])=>key!=='department'||account.department);
  const control=choice('',choices,value);
  control.setAttribute('aria-label','可见范围');
  return control;
}
function useDocument(doc) {
  if (controller || loadingSession) return deskNote('请等待当前请求完成。',true);
  mode(true,doc);desk.close();input.focus();
}
async function importPanel(ticket) {
  await refreshDocs();
  const create=group('导入资料','支持有文本层的 PDF、Excel、CSV、Markdown 和 TXT。单文件最多 10 MiB，提取后的文本最多 1 MiB。表格首行为列名。');
  const fileInput=textField('import-file','',{type:'file',accept:$('picker').accept,required:false});
  const selected=sheet('','file-preview');
  const layout=choice('import-layout',[['pairs','按列名生成键值对'],['html','保留表格结构（HTML）']],'pairs');
  const visible=scopeField();
  const previous=()=>documents.find(d=>d.editable && d.name.normalize().toLowerCase()===draftUpload?.name.normalize().toLowerCase());
  function preview() {
    const old=previous();
    selected.textContent=draftUpload?draftUpload.name+' · '+Math.ceil(draftUpload.size/1024)+' KiB'+
      (old?' · 将替换已有版本':''):'还没有选择文件';
    layout.disabled=!/\.(xlsx?|csv)$/i.test(draftUpload?.name || '');
    visible.value=old?.visibility==='department'&&!account.department?'private':old?.visibility || 'private';
  }
  fileInput.onchange=()=>{if(fileInput.files.length) {draftUpload=fileInput.files[0];preview();}};
  preview();
  const form=formOf('开始导入',[field('选择文件',fileInput),field('表格处理',layout),field('可见范围',visible)],async()=>{
    if (!draftUpload) return fileInput.click();
    const old=previous();
    if (old && !confirm('将用新文件替换「'+old.name+'」，并应用当前可见范围。继续？')) return;
    if (visible.value!=='private' && !confirm('导入后将对'+visibilityNames[visible.value]+'共享此资料。继续？')) return;
    const headers={'X-Requested-With':'TravelDesk'};
    if(old) headers['If-Match']='"'+old.version+'"';
    const body=new FormData();
    body.append('file',draftUpload);
    body.append('visibility',visible.value);
    body.append('layout',layout.disabled?'pairs':layout.value);
    const uploaded=draftUpload;
    await api('imports',{method:'POST',headers,body});
    if (draftUpload===uploaded) draftUpload=null;
    if (ticket===tabTicket) {
      await openDesk('imports');deskNote('任务已提交，可以关闭工作台继续对话。');
    } else notify('已提交导入任务。');
    watchImports();
  });
  form.classList.add('import-form');create.append(form,selected);
  const jobs=group('最近导入');
  const available=group('可用资料','更改共享后，新检索按最新权限执行。已保存的历史对话会保留原来的回答和引用。');
  const jobRows=element('div');
  const docRows=element('div');
  jobs.append(jobRows);available.append(docRows);
  function renderDocs() {
    docRows.replaceChildren();
    if (!documents.length) docRows.append(sheet('还没有可用的文档。','dim'));
    for (const doc of documents) {
      const info=element('div');
      info.append(element('b','',doc.name),sheet([doc.owner, visibilityNames[doc.visibility],
        doc.parents+' 父段',doc.chunks+' 子段'].join(' · '),'dim'));
      const controls=rowGroup();
      if(doc.editable) {
        const share=scopeField(doc.visibility);
        controls.append(share,button('保存权限',async()=>{
          if(share.value===doc.visibility) return deskNote('共享范围没有变化。');
          if(!confirm('将「'+doc.name+'」设为'+visibilityNames[share.value]+'可见？')) return;
          await deskFetch('documents/'+doc.id+'/visibility','PUT',{visibility:share.value});
          await refreshDocs();renderDocs();deskNote('已更新文档权限。');
        },'link-button'));
      }
      controls.append(button('带入对话',()=>useDocument(doc)));
      const row=element('div','order-item');
      row.append(info,controls);docRows.append(row);
    }
  }
  const phases={queued:'排队中',parsing:'解析中',indexing:'正在索引',retry:'等待重试',done:'已完成',failed:'失败'};
  function renderJobs(items) {
    jobs.hidden=!items.length;jobRows.replaceChildren();
    for(const job of items) {
      const row=element('div','order-item');
      const info=element('div');
      info.append(element('b','',job.name),sheet([job.note,job.attempts?'执行 '+job.attempts+' 次':'',
        new Date(job.updated).toLocaleString('zh-CN',{hour12:false})].filter(Boolean).join(' · '),'dim'));
      const controls=rowGroup(element('span',job.phase==='failed'?'badge warning':'badge',phases[job.phase]||job.phase));
      const doc=documents.find(d=>d.id===job.documentId);
      if (doc) controls.append(button('带入对话',()=>useDocument(doc)));
      row.append(info,controls);jobRows.append(row);
    }
  }
  const items=await deskFetch('imports');
  renderDocs();renderJobs(items);
  if (ticket===tabTicket) {
    importDisplay={ticket,renderJobs,renderDocs};
    if (items.some(pendingImport)) watchImports();
  }
  return [create,jobs,available];
}

let importDisplay=null,readingJobs=false;
const pendingImport=job=>!['done','failed'].includes(job.phase);
function watchImports() {
  clearTimeout(importTimer);
  importTimer=setTimeout(async()=>{
    if (readingJobs) return watchImports();
    readingJobs=true;
    try {
      const jobs=await deskFetch('imports');
      const changed=jobs.some(j=>j.documentId && !documents.some(d=>d.id===j.documentId && d.editable));
      const busy=jobs.some(pendingImport);
      if(changed || !busy) {
        await refreshDocs();showIndexState();
      }
      if(importDisplay?.ticket===tabTicket && desk.open) {
        importDisplay.renderJobs(jobs);
        if(changed || !busy) importDisplay.renderDocs();
      }
      if(busy) watchImports();
    } catch(err) {deskNote(err.message,true);}
    finally {readingJobs=false;}
  },1800);
}


async function statsPanel() {
  const data=await deskFetch('insights?system='+systemView);
  const total=data.total;
  const since=new Date(total.since).toLocaleDateString('zh-CN');
  const main=group((data.system?'全工作区':'我的')+'累计用量','自 '+since+' 起，按模型上报的已知 Token 统计。摘要已包含在对话中，向量单独统计。');
  if (account.admin) {
    main.append(rowGroup(button(data.system?'查看我的用量':'查看全工作区',()=>{
      systemView=!systemView;return openDesk('stats');
    })));
  }
  main.append(usageLine('对话 · '+total.chat.calls+' 次',measuredTotal(total.chat)+' Token'),breakdown(total.chat));
  main.append(usageLine('其中自动摘要',measuredTotal(total.summaries)),
    usageLine('查询向量',measuredTotal(total.embeddings)),
    usageLine('索引向量'+(data.system?'':'（后台任务计入全局）'),measuredTotal(total.indexing)),
    usageLine('平均响应耗时',total.chat.calls && data.averageMs?durationLabel(data.averageMs):'—'),
    usageLine('平均首字耗时',data.firstMs?durationLabel(data.firstMs):'—'));
  if (data.writeFailures) main.append(sheet('本次服务运行中有 '+data.writeFailures+' 条用量未写入。','error'));
  const chart=group('近 7 天','按北京时间统计。深绿为对话，浅绿为向量。');
  const bars=element('div','week-chart');
  const max=Math.max(...data.trend.map(t=>t.tokens+t.vectors),1);
  for(const day of data.trend) {
    const bar=element('div');
    const tooltip=day.date+' · 对话 '+day.tokens+' · 向量 '+day.vectors+' · '+day.calls+' 次调用';
    bar.title=tooltip;bar.setAttribute('aria-label',tooltip);bar.setAttribute('role','img');
    const stack=element('div','bar-stack');
    for(const amount of [day.vectors,day.tokens]) {
      const size=element('div');
      size.style.height=(amount/max*100)+'%';stack.append(size);
    }
    bar.append(element('b','',Intl.NumberFormat('zh-CN',{notation:'compact',maximumFractionDigits:1}).format(day.tokens+day.vectors)),
      stack,element('small','',day.date.slice(5).replace('-','/')));
    bars.append(bar);
  }
  chart.append(bars);
  const stats=(title,entries,chat=false)=>{
    const block=group(title);
    if(!entries.length) block.append(sheet('暂无模型调用记录。','dim'));
    else block.append(tableView([chat?'对话':'模型','调用','输入','输出','合计','失败'],entries.map(({name,usage:t})=>[
      chat?(conversations.find(c=>c.id===name)?.title || name.slice(0,8)):name,t.calls,tokenNumber(t.inputTokens),
      tokenNumber(t.outputTokens),measuredTotal(t),t.failed])));
    return block;
  };
  const parts=[main,chart,stats('按模型统计',data.models)];
  if (!data.system) parts.push(stats('最近对话 · 最多 20 条',data.conversations,true));
  return parts;
}

async function opsPanel() {
  const data=await deskFetch('ops');
  const system=group('服务状态','配置在本机生效。图谱和工具进程在首次查询时启动。');
  system.append(usageLine('数据库',data.database),usageLine('Redis',data.redis),usageLine('知识图谱',data.graph),
    usageLine('MCP',data.mcp),usageLine('用量写入失败',data.meterFailures),button('刷新状态',()=>openDesk('ops')));
  const hooks=group('处理流程 · Hooks','全局设置从下一轮请求起生效。关闭对应处理后，将覆盖对话内的开关。');
  for(const hook of data.hooks) {
    const detail=element('div');
    detail.append(element('b','',hook.name),sheet(hook.point,'dim'));
    const toggle=button(hook.enabled?'已开启':'已关闭',async()=>{
      if(!confirm('将为所有账号'+(hook.enabled?'关闭':'开启')+'“'+hook.name+'”，确定？')) return;
      await deskFetch('ops/hooks/'+hook.id,'PUT',{enabled:!hook.enabled});
      await openDesk('ops');deskNote('已更新“'+hook.name+'”。');
    },'switch-btn');
    toggle.setAttribute('aria-pressed',hook.enabled);toggle.setAttribute('aria-label',hook.name);
    const row=element('div','order-item');row.append(detail,toggle);hooks.append(row);
  }
  const circuits=group('工具熔断','连续失败 3 次会暂停调用，30 秒后允许一次恢复探测。');
  const states={OPEN:'熔断',HALF_OPEN:'半开',CLOSED:'正常'};
  circuits.append(tableView(['工具','状态','连续失败','可重试时间','操作'],data.tools.map(entry=>[
    entry.tool,states[entry.state],entry.failures,entry.retryAt?new Date(entry.retryAt).toLocaleTimeString('zh-CN'):'—',
    button('重置',async()=>{
      if(!confirm('清空 '+entry.tool+' 的失败记录，并允许重新调用？')) return;
      await deskFetch('ops/tools/'+entry.tool+'/reset','POST');await openDesk('ops');
    },'link-button')])));
  const timing=group('本次运行分步耗时');
  if(!data.metrics.length) timing.append(sheet('暂无步骤记录。','dim'));
  else timing.append(tableView(['步骤','调用','失败','平均耗时'],data.metrics.map(m=>[
    m.name,m.calls,m.failed,durationLabel(m.elapsedMs/Math.max(m.calls,1))])));
  return [system,circuits,hooks,timing];
}

async function accountPanel() {
  const profile=group(account.name+' · '+(account.admin?'管理员':'成员'),
    '会话、偏好、个人订单和资料均保存在本机。当前部门为'+(account.department || '未分配')+'。');
  profile.append(button('退出登录',async()=>{
    if(controller && !confirm('仍在生成回答，确认中断并退出登录？')) return;
    controller?.abort();
    await deskFetch('auth/logout','POST');
    location.reload();
  }));
  if(!account.admin) return [profile];
  const team=group('账号与部门','同一部门的成员可检索彼此设为部门共享的资料。留空可取消分组。管理员只能审核待办申请，无法查看他人的私有文档和对话。');
  for(const user of await deskFetch('admin/users')) {
    const control=textField('team-'+user.id,'未分配部门',{value:user.department,maxLength:32,required:false});
    const form=formOf('保存',[field(user.name+(user.admin?' · 管理员':''),control)],async()=>{
      if (user.department===control.value.trim()) return deskNote('部门没有变化。');
      if (!confirm('调整 '+user.name+' 的部门将同步改变共享文档范围，继续？')) return;
      await deskFetch('admin/users/'+user.id+'/department','PUT',{department:control.value.trim()});
      account=(await deskFetch('auth/me')).account;
      $('display-team').textContent=[account.admin?'管理员':'成员',account.department || '个人空间'].join(' · ');
      await refreshDocs();await openDesk('account');deskNote('已调整部门。');
    });
    form.classList.add('team-form');team.append(form);
  }
  return [profile,team];
}

initialize();
