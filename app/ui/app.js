'use strict';
const $ = s => document.querySelector(s);
const esc = v => String(v ?? '').replace(/[&<>"']/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
const paths = {
 shield:'<path d="M12 3 4.5 6v5c0 5 7.5 10 7.5 10s7.5-5 7.5-10V6Z"/><path d="m9 12 2 2 4-4"/>',
 power:'<path d="M12 3v8M7 6a8 8 0 1 0 10 0"/>',
 servers:'<rect x="4" y="3" width="16" height="7" rx="2"/><rect x="4" y="14" width="16" height="7" rx="2"/><path d="M8 6.5h.01M8 17.5h.01M12 6.5h4M12 17.5h4"/>',
 link:'<path d="m10 13 4-4m-7 6-1 1a4 4 0 0 0 6 6l4-4a4 4 0 0 0 0-6M17 9l1-1a4 4 0 0 0-6-6L8 6a4 4 0 0 0 0 6" transform="translate(0 0) scale(.92)"/>',
 settings:'<path d="M4 6h16M4 12h16M4 18h16"/><circle cx="9" cy="6" r="2" fill="var(--surface)"/><circle cx="15" cy="12" r="2" fill="var(--surface)"/><circle cx="9" cy="18" r="2" fill="var(--surface)"/>',
 routing:'<path d="M12 8v5M5 16v-3h14v3"/><circle cx="12" cy="5" r="3"/><rect x="2" y="16" width="6" height="5" rx="1"/><rect x="16" y="16" width="6" height="5" rx="1"/>',
 log:'<rect x="5" y="3" width="14" height="18" rx="2"/><path d="M9 8h6M9 12h6M9 16h4"/>',
 moon:'<path d="M20.8 13A9 9 0 0 1 11 3.2 9 9 0 1 0 20.8 13Z"/>',
 plus:'<path d="M12 5v14M5 12h14"/>', refresh:'<path d="M20 7v5h-5M4 17v-5h5M6 7a7 7 0 0 1 12-1l2 3M4 15l2 3a7 7 0 0 0 12-1"/>',
 arrow:'<path d="m9 5 7 7-7 7"/>', up:'<path d="M12 20V4m-6 6 6-6 6 6"/>', down:'<path d="M12 4v16m-6-6 6 6 6-6"/>',
 clock:'<circle cx="12" cy="12" r="9"/><path d="M12 7v5l3 2"/>', speed:'<path d="M4 19a9 9 0 1 1 16 0M12 13l4-5M5 13h1M18 13h1M12 4v1"/><circle cx="12" cy="14" r="2"/>',
 trash:'<path d="M4 6h16M9 6V3h6v3M6 6l1 15h10l1-15M10 10v7M14 10v7"/>'
};
const icon = name => `<svg viewBox="0 0 24 24" aria-hidden="true">${paths[name] || paths.servers}</svg>`;
paths.tray='<path d="M12 3v11m-4-4 4 4 4-4M4 15v5h16v-5"/>';
const nav = [['home','Подключение','shield'],['servers','Серверы','servers'],['subscriptions','Подписки','link'],['settings','Настройки','settings'],['logs','Журнал','log']];
const connectionModes = [['proxy','Системный прокси'],['tun','TUN · весь трафик устройства']];
const latencyMethods = [['incy','Incy Ping · оценка (GET через сервер ÷ 3,3)'],['proxy','PROXY GET · через подключённый VPN'],['tcp','TCP/UDP · до сервера'],['icmp','ICMP']];
const httpSites = ['yandex.ru','youtube.com','google.com','github.com'];
const dnsKeys = ['dns_server','bootstrap_dns','dns_tls_name'];
let customDns = false;
const statusNames = {disconnected:'Отключено',connecting:'Подключается…',connected:'Подключено',disconnecting:'Отключается…',error:'Ошибка подключения'};
let state = null, tab = 'home', busy = false, search = '', source = 'all', bulkMethod = 'incy', lastSignature = '', toastTimer, dialogSubmit, startupSeen = false;
let subscriptionsBusy = false;
let httpCheck = null;
let httpSiteAddress = '';
let appUpdateChecking=false,appUpdateCheckedAt=null,pendingAppUpdate=null,appUpdatePromptedVersion=null;
const subscriptionRequests = new Set();
const settingsDrafts = new Map(), settingsTimers = new Map();
let settingsSaveQueue = Promise.resolve(), settingsSaving = 0;
let navigationId=0, viewAnimation, pendingTab=null, renderedTab;
const defaultTheme = 'glass';
const appearanceThemes = [['glass','Liquid Glass'],['material','Material'],['amoled','AMOLED'],['simple','Simple']];
const reduceMotion = matchMedia('(prefers-reduced-motion: reduce)');
let appearance, currentAccent;
try { appearance = JSON.parse(localStorage.getItem('lunaris.appearance')) || {}; } catch { appearance = {}; }
if (typeof appearance !== 'object' || Array.isArray(appearance)) appearance = {};
const media = matchMedia('(prefers-color-scheme: dark)');
function applyAppearance(){
  const theme = appearanceThemes.some(([id])=>id===appearance.theme) ? appearance.theme : defaultTheme;
  const scheme = theme === 'amoled' ? 'dark' : ['light','dark'].includes(appearance.scheme) ? appearance.scheme : media.matches ? 'dark' : 'light';
  const glass = theme === 'glass';
  const defaultAccent = scheme === 'dark' ? (glass ? '#aa9aff' : '#399d83') : (glass ? '#5941b2' : '#167663');
  const accent = /^#[0-9a-f]{6}$/i.test(appearance.accent) ? appearance.accent : defaultAccent;
  currentAccent = accent;
  appearance.background = Background.modes.some(([id])=>id===appearance.background) ? appearance.background : 'waves';
  appearance.backgroundIntensity = Number.isFinite(appearance.backgroundIntensity) ? Math.max(10,Math.min(100,appearance.backgroundIntensity)) : 60;
  document.documentElement.dataset.theme = theme;
  document.documentElement.dataset.scheme = scheme;
  document.documentElement.dataset.background = appearance.background;
  document.documentElement.style.setProperty('--accent',accent);
  const accentInput = $('#accent-color');
  if(accentInput&&accentInput.value!==accent)accentInput.value=accent;
  Background.set({mode:appearance.background,intensity:appearance.backgroundIntensity/100,accent,dark:scheme==='dark'});
  const slider = $('#background-intensity'), output = $('#background-intensity-value');
  if(slider)slider.disabled=appearance.background==='none';
  if(output)output.textContent=`${appearance.backgroundIntensity}%`;
  try { localStorage.setItem('lunaris.appearance',JSON.stringify(appearance)); } catch { /* WebView storage may be disabled. */ }
}
applyAppearance();
reduceMotion.addEventListener('change',()=>{if(reduceMotion.matches)viewAnimation?.cancel();});
media.addEventListener('change',applyAppearance);
const native = () => window.__TAURI__?.core?.invoke;
async function rpc(method,args={}){
  if(!native()) throw Error('Откройте установленное приложение Lunaris client. В браузере доступен только просмотр интерфейса.');
  return await native()('api',{method,args});
}
function toast(message){ $('#toast').textContent=message;$('#toast').classList.add('visible');clearTimeout(toastTimer);toastTimer=setTimeout(()=>$('#toast').classList.remove('visible'),5500); }
function bytes(n){const units=['Б','КБ','МБ','ГБ','ТБ'];let i=0;while(n>=1000&&i<4){n/=1000;i++;}return `${i?n.toFixed(1):n} ${units[i]}`;}
function duration(n){return [Math.floor(n/3600),Math.floor(n/60)%60,n%60].map(x=>String(x).padStart(2,'0')).join(':');}
function subscriptionExpiry(s,now=Date.now()){
 const seconds=s.userinfo?.expire;
 if(typeof seconds!=='number'||!Number.isFinite(seconds)||seconds<=0)return null;
 const date=new Date(seconds*1000);
 if(!Number.isFinite(date.getTime()))return null;
 const remaining=date.getTime()-now,expired=remaining<=0,days=expired?0:Math.ceil(remaining/86400000);
 const status=expired?'expired':days<=3?'soon':'active';
 const message=expired?'Подписка закончилась':status==='soon'?`Подписка заканчивается через ${days} ${days===1?'день':'дня'}`:'';
 return {date,status,days,message};
}
function expiryTime(expiry){return `<time datetime="${expiry.date.toISOString()}">${esc(expiry.date.toLocaleString('ru-RU',{day:'2-digit',month:'2-digit',year:'numeric',hour:'2-digit',minute:'2-digit'}))}</time>`;}
function subscriptionValidity(s){
 const expiry=subscriptionExpiry(s);
 if(!expiry)return `<p class="subscription-expiry">${icon('clock')}<span>Срок действия не указан</span></p>`;
 return `<p class="subscription-expiry ${expiry.status}">${icon('clock')}<span>${expiry.status==='expired'?'Срок действия истёк':'Действует до'} ${expiryTime(expiry)}${expiry.status==='soon'?`<strong>${esc(expiry.message)}</strong>`:''}</span></p>`;
}
function homeSubscriptionDescription(){
 const profile=state.profiles.find(p=>p.key===state.selected);
 const subscription=state.subscriptions.find(s=>s.id===profile?.source_id);
 if(!subscription||subscription.kind==='qwdtt')return '';
 return `<div class="card home-subscription-description"><span class="caption">Описание подписки · ${esc(subscription.name)}</span><p class="subscription-description${subscription.description?'':' muted'}">${esc(subscription.description||'Создатель подписки не добавил описание.')}</p></div>`;
}
function subscriptionNotices(){
 return state.subscriptions.map(s=>{
  const expiry=subscriptionExpiry(s);
  if(!expiry||expiry.status==='active')return '';
  return `<div class="subscription-notice ${expiry.status}">${icon('clock')}<div><strong>${esc(expiry.message)}</strong><p>${esc(s.name)} · ${expiry.status==='expired'?'Действовала до':'Действует до'} ${expiryTime(expiry)}</p><button class="text-button" data-tab="subscriptions">Открыть подписки →</button></div></div>`;
 }).join('');
}
function nameHtml(value){return esc(value).replace(/[\u{1f1e6}-\u{1f1ff}]{2}/gu,flag=>{const code=[...flag].map(c=>String.fromCharCode(c.codePointAt(0)-0x1f1e6+65)).join('');return `<img src="flags/${code}.svg" alt="${flag}">`;});}
function btn(label,action,ico='',primary=false,extra=''){return `<button type="button" class="button${primary?' primary':''}" data-action="${action}" ${extra}>${ico?icon(ico):''}${label}</button>`;}
function navHtml(){return nav.map(([id,label,ico])=>`<button class="nav-item${tab===id?' active':''}" data-tab="${id}" ${tab===id?'aria-current="page"':''}>${icon(ico)}<span>${label}</span></button>`).join('');}
function visibleProfiles(){return state.profiles.filter(p=>(`${p.name} ${p.protocol}`).toLocaleLowerCase().includes(search.toLocaleLowerCase())&&(source==='all'||(source==='manual'?!p.source_id:p.source_id===source)));}
function homeProfiles(){
 const selected=state.profiles.find(p=>p.key===state.selected);
 return selected?state.profiles.filter(p=>(p.source_id??null)===(selected.source_id??null)):state.profiles;
}
function bulkLatencySelect(){return `<select id="bulk-method" aria-label="Способ проверки задержки серверов"><option value="tcp" ${bulkMethod==='tcp'?'selected':''}>TCP/UDP</option><option value="icmp" ${bulkMethod==='icmp'?'selected':''}>ICMP</option><option value="proxy" ${bulkMethod==='proxy'?'selected':''}>PROXY GET</option><option value="incy" ${bulkMethod==='incy'?'selected':''}>Incy Ping (оценка)</option></select>`;}
function sortedProfiles(profiles){
 if(settingValue('auto_sort_ping')===false)return profiles;
 const ping=p=>{const r=state.latency[p.key];return !r?.error&&typeof r?.milliseconds==='number'&&Number.isFinite(r.milliseconds)&&r.milliseconds>=0?r.milliseconds:Infinity;};
 // Sort a copy: equal, unavailable and unmeasured results keep their source order.
 return [...profiles].sort((a,b)=>ping(a)-ping(b));
}
function autoSortControl(){return `<form id="sort-form" class="server-sort-form">${check('Автосортировка по пингу','auto_sort_ping')}</form>`;}
function autoServerRow(){
 if(!state.profiles.some(p=>p.protocol!=='qwdtt'))return '';
 const selected=state.settings.auto_server;
 const winner=selected?state.profiles.find(p=>p.key===state.auto_server_result&&p.key===state.selected):null;
 const caption=!selected?'Среди всех доступных серверов'
  :state.auto_selecting?'Подбираем сервер…'
  :state.auto_server_error?esc(state.auto_server_error)
  :winner?`Выбран · ${esc(winner.name)}`:'Сервер будет выбран при подключении';
 return `<div class="server-row auto-server-row${selected?' selected':''}"><button type="button" class="select-server" data-action="select-auto-server" aria-pressed="${!!selected}" ${state.auto_selecting&&selected?'disabled':''}><span class="radio"></span><span class="server-meta"><span class="server-name">Автовыбор</span><span class="caption" aria-live="polite">${caption}</span></span></button></div>`;
}
function serverRows(profiles){
  const auto=autoServerRow();
  if(!profiles.length) return auto+`<div class="empty">${icon('servers')}<h3>${state.profiles.length?'Ничего не найдено':'Ваш первый сервер'}</h3><p>${state.profiles.length?'Попробуйте другой запрос или источник.':'Добавьте подписку или вставьте ссылку на сервер, чтобы подключиться.'}</p>${state.profiles.length?'':btn('Добавить сервер','import','plus',true)}</div>`;
  const sources = Object.fromEntries(state.subscriptions.map(s=>[s.id,s.name]));
  return auto+sortedProfiles(profiles).map(p=>{const result=state.latency[p.key],selected=(!auto||!state.settings.auto_server)&&state.selected===p.key;return `<div class="server-row${selected?' selected':''}"><button type="button" class="select-server" data-action="select" data-key="${esc(p.key)}" aria-pressed="${selected}"><span class="radio"></span><span class="server-meta"><span class="server-name">${nameHtml(p.name)}</span><span class="caption">${esc(sources[p.source_id] || 'Добавлен вручную')}</span></span></button><span class="protocol">${esc(p.protocol)}</span><span class="latency${result?.milliseconds!=null?' good':''}">${esc(result?.label || (state.measuring?'…':'—'))}</span>${!p.source_id&&tab==='servers'?`<button class="icon-button" data-action="remove-profile" data-key="${esc(p.key)}" title="Удалить сервер" aria-label="Удалить сервер">${icon('trash')}</button>`:''}</div>`;}).join('');
}
const siteCheckResults=`<dl id="http-site-results" class="http-site-results" aria-label="Результаты проверки сайтов" aria-live="polite"></dl>`;
const siteCheckButton=`<button type="button" class="button" id="check-http-sites" data-action="check-http-sites">Проверить HTTP</button>`;
function home(){
 const p=state.profiles.find(p=>p.key===state.selected), android=state.platform==='android';
 const profiles=homeProfiles(),subscription=state.subscriptions.find(s=>s.id===p?.source_id);
 const choosing=state.settings.auto_server&&state.auto_selecting;
 return `<section class="card connect-card">
   <div class="connection-overview${android?'':' windows'}">
     <div class="connection-latency">
       <button type="button" class="icon-button" id="measure-selected" data-action="measure-selected" aria-label="Проверить задержку">${icon('speed')}</button>
       <span class="connection-latency-result" role="status" aria-live="polite" aria-atomic="true"><strong id="stat-latency">—</strong></span>
     </div>
     <div class="orb-wrap">
       <button type="button" class="connect-orb ${state.status}" data-action="toggle" aria-label="Подключить VPN" ${!p?'disabled':''}>${icon('power')}</button>
     </div>
     ${android?'':`<div class="connection-sites">
       ${siteCheckButton}
       ${siteCheckResults}
     </div>`}
   </div>
   <div class="selected-server"><span class="server-avatar">${icon('servers')}</span><div class="server-meta"><div class="server-name">${choosing?'Подбираем сервер…':p?nameHtml(p.name):'Сервер не выбран'}</div><div class="caption">${choosing?'Автовыбор':p?esc(p.protocol.toUpperCase()):'Начните с добавления подписки'}</div></div><button class="text-button" data-tab="servers">Изменить ${icon('arrow')}</button></div>
   ${android?`<form class="connection-sites-mobile" id="http-site-form">
     ${siteCheckButton}
     ${siteCheckResults}
     <label for="http-site-address">Задержка до другого сайта</label>
     <div class="site-check-controls">
       <input id="http-site-address" type="text" inputmode="url" value="${esc(httpSiteAddress)}" placeholder="example.com" maxlength="2048" autocomplete="off" autocapitalize="none" spellcheck="false">
       <button type="submit" class="button" id="check-custom-site">Проверить</button>
     </div>
   </form>`:''}
 </section>
 <div id="connection-error"></div>
 <div class="stats"><div class="card stat"><span class="stat-label">${icon('up')}Отправлено</span><strong id="stat-up">0 Б</strong></div><div class="card stat"><span class="stat-label">${icon('down')}Получено</span><strong id="stat-down">0 Б</strong></div><div class="card stat"><span class="stat-label">${icon('clock')}Время сессии</span><strong id="stat-time">00:00:00</strong></div></div>
 <form id="settings-form" class="card connection-settings"><div class="field-grid">${android?'':select('Способ подключения','mode',connectionModes)}${select('Способ проверки задержки','latency_method',latencyMethods)}</div>${android?'':'<p class="helper">Способ подключения применится при следующем сеансе. TUN требует прав администратора.</p>'}</form>
 ${homeSubscriptionDescription()}<div class="subscription-notices" role="status" aria-live="polite">${subscriptionNotices()}</div>
 <div class="section-heading"><div><h2>Серверы<span class="count">${profiles.length}</span></h2>${p?`<p class="caption home-server-source">${esc(subscription?.name||'Добавлены вручную')}</p>`:''}</div><div class="actions server-actions">${bulkLatencySelect()}${btn(state.measuring?'Остановить':'Проверить','measure','speed')}${btn('Добавить','import','plus')}</div></div>${autoSortControl()}<div id="measure-progress" class="measure-progress"></div><div class="server-list" id="server-list">${serverRows(profiles)}</div>`;
}
function servers(){return `<div class="section-heading"><h2>Все серверы<span class="count">${state.profiles.length}</span></h2>${btn('Импорт','import','plus',true)}</div><div class="toolbar"><input id="search" type="search" placeholder="Поиск по названию и протоколу" aria-label="Поиск серверов" value="${esc(search)}"><select id="source-filter" aria-label="Источник"><option value="all">Все источники</option><option value="manual">Вручную</option>${state.subscriptions.map(s=>`<option value="${esc(s.id)}" ${source===s.id?'selected':''}>${esc(s.name)}</option>`).join('')}</select>${bulkLatencySelect()}${btn(state.measuring?'Остановить':'Проверить все','measure','speed')}</div>${autoSortControl()}<div id="measure-progress" class="measure-progress"></div><div class="server-list" id="server-list">${serverRows(visibleProfiles())}</div>`;}
function subscriptions(){
 const canRefresh=state.subscriptions.some(subscription=>subscription.kind!=='qwdtt');
 return `<div class="section-heading"><h2>Ваши подписки</h2><div class="actions">${canRefresh?btn('Обновить все','update-all','refresh'):''}${btn('Добавить','subscription','plus',true)}</div></div>${state.subscriptions.length?state.subscriptions.map(s=>`<section class="card subscription">
  <div class="subscription-top"><div><h3>${esc(s.name)}</h3><p class="caption">${s.kind==='qwdtt'?'qWDTT · Локальный профиль':`${s.count} серверов · ${s.last_success?'Обновлено '+new Date(s.last_success*1000).toLocaleString('ru-RU'):'Ещё не обновлялась'}`}</p>${s.rejected?`<p class="caption">Отклонено профилей: ${s.rejected}</p>`:''}</div><div class="actions">${s.kind==='qwdtt'?'':`<button class="icon-button" data-action="update-subscription" data-id="${esc(s.id)}" aria-label="Обновить подписку">${icon('refresh')}</button>`}<button class="icon-button" data-action="remove-subscription" data-id="${esc(s.id)}" aria-label="Удалить подписку">${icon('trash')}</button></div></div>
  ${s.description?`<p class="subscription-description">${esc(s.description)}</p>`:''}${s.kind==='qwdtt'?'':subscriptionValidity(s)}
  ${s.error?`<p class="error-box">${esc(s.error)}</p>`:''}${['upload','download','total'].some(key=>s.userinfo?.[key]!=null)?`<p class="caption">Использовано: ${bytes((s.userinfo.upload||0)+(s.userinfo.download||0))}${s.userinfo.total?' из '+bytes(s.userinfo.total):''}</p>`:''}</section>`).join(''):`<div class="empty">${icon('link')}<h3>Все серверы по одной ссылке</h3><p>Подписки обновляются автоматически. Ссылка хранится в защищённом хранилище устройства.</p>${btn('Добавить подписку','subscription','plus',true)}</div>`}`;
}
function settingValue(key){return settingsDrafts.has(key)?settingsDrafts.get(key).raw:state.settings[key];}
function settingError(key){const error=settingsDrafts.get(key)?.error||'';return `<span class="helper field-error" id="setting-error-${key}" ${error?'':'hidden'}>${esc(error)}</span>`;}
function settingAttributes(key){return `aria-describedby="setting-error-${key}"${settingsDrafts.get(key)?.error?' aria-invalid="true"':''}`;}
function input(label,key,type='text',help='',readOnly=false){
 const [min,max]=key==='server_timeout_secs'?[1,30]:key==='auto_server_minutes'?[1,10080]:key==='update_minutes'?[0,10080]:[1024,65535];
 return `<label class="field">${label}<input name="${key}" type="${type}" value="${esc(settingValue(key))}" ${settingAttributes(key)} ${readOnly?'readonly':''} ${type==='number'?`step="1" min="${min}" max="${max}" required`:type==='url'?'required':''}>${help?`<span class="helper">${help}</span>`:''}${settingError(key)}</label>`;
}
function select(label,key,options){return `<label class="field">${label}<select name="${key}" ${settingAttributes(key)}>${options.map(([v,l])=>`<option value="${v}" ${settingValue(key)===v?'selected':''}>${l}</option>`).join('')}</select>${settingError(key)}</label>`;}
function check(label,key,help=''){return `<label class="check-field"><input type="checkbox" name="${key}" ${settingAttributes(key)} ${settingValue(key)?'checked':''}><span>${label}${help?`<small>${help}</small>`:''}${settingError(key)}</span></label>`;}
function section(title,ico,content,open=false){return `<details class="card settings-section" ${open?'open':''}><summary>${icon(ico)}${title}</summary><div class="settings-content">${content}</div></details>`;}
function dnsPresets(){return (state.dns_presets??[]).filter(preset=>preset.id!=='cloudflare'||settingValue('cloudflare_dns')===true).map(preset=>({...preset,bootstrap_dns:preset.bootstrap_dns??preset.dns_server}));}
function dnsPreset(){return customDns?'custom':dnsPresets().find(preset=>dnsKeys.every(key=>settingValue(key)===preset[key]))?.id||'custom';}
function dnsFields(){
 const readOnly=dnsPreset()!=='custom';
 return `<div class="field-grid">${input('IP DNS-сервера','dns_server','text','',readOnly)}${input('TLS-имя DNS','dns_tls_name','text','',readOnly)}</div>${input('Bootstrap DNS','bootstrap_dns','text','IP для разрешения адреса VPN-сервера до запуска туннеля.',readOnly)}${readOnly?'<p class="helper">Чтобы ввести свои адреса, выберите «Свой вариант».</p>':''}`;
}
function dnsSettings(){
 const selected=dnsPreset();
 return `${check('Включить Cloudflare DNS','cloudflare_dns','Для ручного выбора, автоподбора и Bootstrap DNS. Изменения вступят в силу при следующем подключении.')}
 ${check('Автоподбор DNS','auto_dns','При подключении выбирается самый быстрый DNS вне списка исключений. Bootstrap DNS задаётся отдельно.')}
 ${exclusions('dns')}<p class="helper" id="active-dns" role="status"></p>
 ${select('Протокол DNS','dns_kind',[['https','HTTPS'],['tls','TLS'],['udp','UDP']])}
 ${settingValue('auto_dns')?input('Bootstrap DNS','bootstrap_dns'):`
 <label class="field">DNS-сервис вручную<select id="dns-preset">${[...dnsPresets(),{id:'custom',label:'Свой вариант'}].map(({id,label})=>`<option value="${esc(id)}" ${selected===id?'selected':''}>${esc(label)}</option>`).join('')}</select></label>
 <div id="dns-fields">${dnsFields()}</div>`}`;
}
function selectDnsPreset(id){
 const preset=dnsPresets().find(preset=>preset.id===id);
 if(id!=='custom'&&!preset)return;
 customDns=id==='custom';
 if(preset){
  const entries=dnsKeys.map(key=>{
   const pending=settingsTimers.get(key);if(pending){clearTimeout(pending.timer);settingsTimers.delete(key);}
   const draft={raw:preset[key],value:preset[key],error:''};settingsDrafts.set(key,draft);
   return [key,draft];
  });
  queueSettings(entries);
 }
 if($('#dns-fields'))$('#dns-fields').innerHTML=dnsFields();
 updateSettingsSaveStatus();
}
function exclusionOptions(kind){
 if(kind==='dns')return new Map(dnsPresets().filter(preset=>!preset.manual_only).map(({id,label})=>[id,label]));
 const sources=new Map(state.subscriptions.map(({id,name})=>[id,name]));
 return new Map(state.profiles.map(p=>[p.key,`${p.name} · ${sources.get(p.source_id)||'Вручную'} · ${p.protocol.toUpperCase()}`]));
}
function exclusionFields(kind){
 const key=`${kind}_exclusions`;
 const excluded=new Set(settingValue(key)??[]), options=exclusionOptions(kind);
 const available=[...options].filter(([id])=>!excluded.has(id));
 const choices=available.map(([id,label])=>`<option value="${esc(id)}">${esc(label)}</option>`).join('');
 const disabled=available.length?'':'disabled';
 const rows=[...excluded].filter(id=>kind!=='dns'||options.has(id)).map(id=>{
  const label=esc(options.get(id)||'Нет в текущем списке');
  const remove=btn('Убрать','remove-exclusion','',false,`data-kind="${kind}" data-id="${esc(id)}" aria-label="Убрать исключение: ${label}"`);
  return `<li><span>${label}</span>${remove}</li>`;
 }).join('');
 return `<label class="field">${kind==='dns'?'DNS-сервис для исключения':'VPN-сервер для исключения'}
 <select id="${kind}-exclusion" name="${key}" ${settingAttributes(key)} ${disabled}>${choices||'<option>Нет вариантов</option>'}</select>${settingError(key)}</label>
 ${btn('Добавить исключение','add-exclusion','plus',false,`data-kind="${kind}" ${disabled}`)}
 ${rows?`<ul class="exclusion-list">${rows}</ul>`:''}`;
}
function exclusions(kind){return `<div class="exclusion-settings" id="${kind}-exclusions">${exclusionFields(kind)}</div>`;}
function changeExclusion(kind,id,add){
 if(!['dns','server'].includes(kind)||!id)return;
 const key=`${kind}_exclusions`, current=settingValue(key)??[];
 if(add&&(current.includes(id)||!exclusionOptions(kind).has(id)))return;
 const value=add?[...current,id]:current.filter(item=>item!==id);
 const draft={raw:value,value,error:''};
 settingsDrafts.set(key,draft);
 $(`#${kind}-exclusions`).innerHTML=exclusionFields(kind);
 queueSetting(key,draft);
}
function routingSettings(){
 const value=settingValue('bypass_domains')??[],text=Array.isArray(value)?value.join('\n'):value;
 return `${check('Напрямую для доменов .ru, .su и .рф','bypass_russian_domains')}
 <label class="field">Свои домены в обход VPN<textarea name="bypass_domains" rows="6" placeholder="example.com&#10;пример.рф" spellcheck="false" autocapitalize="none" autocomplete="off" ${settingAttributes('bypass_domains')}>${esc(text)}</textarea><span class="helper">По одному домену на строку, без https:// и путей. Домен и все его поддомены будут открываться напрямую. Чтобы убрать обход, удалите домен из списка.</span>${settingError('bypass_domains')}</label>
 <p class="helper">Список работает независимо от переключателя зон. DNS остаётся через VPN. Изменения сохраняются автоматически и применятся при следующем подключении.</p>`;
}
function settings(){
 const a=state.platform==='android';
 const cores=[['sing-box','sing-box / Xray'],['sing-box-only','sing-box'],['mihomo','Mihomo']];
 return `<form id="settings-form">
 ${section('Подключение','shield',`<div class="field-grid">${!a?select('Режим','mode',connectionModes):''}${select('Ядро','core',cores)}${!a?input('Порт прокси','mixed_port','number')+input('Порт управления','api_port','number'):''}</div>${check('IPv6','ipv6')}${check('Проверять HTTPS при подключении','verify_connection','Подтверждает доступ к интернету перед статусом «Подключено».')}${select('Способ проверки задержки','latency_method',latencyMethods)}${input('Тайм-аут проверки сервера, с (1–30)','server_timeout_secs','number','От 1 до 30 секунд, по умолчанию 5. При ускоренном автовыборе время ожидания Proxy GET зависит от задержки TCP/UDP и не превышает этот предел.')+input('Адрес проверки HTTPS','probe_url','url')}${!a?input('Путь к sing-box (необязательно)','core_path')+input('Путь к Mihomo (необязательно)','mihomo_path')+'<p class="helper">Режим TUN требует запуска приложения от имени администратора.</p>':''}`)}
 ${section('Маршрутизация','routing',routingSettings())}
 ${section('Серверы','servers',`${check('Автоподбор VPN-сервера','auto_server','При подключении проверяет серверы выбранным методом. Для qWDTT используется PROXY GET.')}${check('Ускоренный автовыбор','fast_auto_server','При автовыборе ядра первым проверяется Mihomo. Перед Proxy GET основные серверы проверяются по TCP, Hysteria2 — по UDP. Резервные проверяются только при неудаче основных.')}${check('Не сменять автовыбранный сервер, если он работает','keep_working_auto_server')}${input('Интервал автоподбора, минуты','auto_server_minutes','number','Как часто проверять серверы выбранного источника при включённом автоподборе. От 1 до 10 080 минут.')}${exclusions('server')}${check('Автосортировка по пингу','auto_sort_ping','Меньший пинг выше; недоступные и непроверенные серверы в конце.')}`)}
 ${!a?section('Окно и трей','settings',`${check('Сворачивать в трей','minimize_to_tray','При нажатии кнопки сворачивания окно скрывается в трей.')}${check('Оставлять в трее при закрытии окна','close_to_tray','VPN продолжает работать. Для завершения выберите «Выход» в меню трея.')}<p class="helper">Нажмите значок в трее, чтобы открыть приложение; правая кнопка открывает меню управления.</p>`):''}
 ${section('DNS','servers',`<div id="dns-settings">${dnsSettings()}</div>`)}
 ${section('Обновление подписок','link',`${check('Обновлять при запуске','update_on_start')}${input('Интервал обновления, минуты','update_minutes','number','0 — автоматическое обновление выключено.')}`)}
 ${section('Обновление приложения','refresh',`<p class="helper">Новые версии проверяются при запуске. Источник: GitHub · GodPens656/Lunaris-VPN.</p>${btn('Проверить обновление','check-app-update','refresh')}`)}
 <div class="settings-footer"><span id="settings-save-status" class="helper" role="status" aria-live="polite">Настройки сохраняются автоматически.</span><span class="helper">Изменения подключения применятся при следующем сеансе.</span></div></form>
 ${section('Внешний вид','moon','<p class="muted">Тема, цвет и оформление приложения.</p>'+btn('Настроить оформление','appearance','moon'))}
 <p class="muted">Lunaris client 0.9.0 · Tauri 2<br>sing-box ${esc(state.cores['sing-box'])} · Mihomo ${esc(state.cores.mihomo)}</p>`;
}
function logs(){return `<div class="section-heading"><h2>Журнал подключения</h2></div><p class="muted" style="margin-bottom:16px">Последние 300 записей. Ссылки, пароли и ключи скрыты. Журнал хранится в памяти.</p><div class="card log" id="log-lines">${esc(state.logs.join('\n') || 'Записей пока нет.')}</div>`;}
function render(){
 if(renderedTab!==tab){
  const index=nav.findIndex(([id])=>id===tab),html=navHtml();
  for(const menu of [$('#desktop-nav'),$('#mobile-nav')]){
   menu.innerHTML=html;
   menu.style.setProperty('--nav-index',index);
   menu.style.setProperty('--nav-count',nav.length);
  }
  $('#page-title').textContent=nav[index][1];
  renderedTab=tab;
 }
 if(!state)return;
 const focus=tab==='home'&&document.activeElement?.id==='http-site-address'?document.activeElement:null;
 $('#view').innerHTML=({home,servers,subscriptions,settings,logs}[tab]||home)();
 if(focus){
  const input=$('#http-site-address');
  input.focus({preventScroll:true});
  input.setSelectionRange(focus.selectionStart,focus.selectionEnd);
 }
 if($('#source-filter'))$('#source-filter').value=source;if($('#bulk-method'))$('#bulk-method').value=bulkMethod;
 updateStatus();lastSignature=signature();
 updateSettingsSaveStatus();
}
function signature(){return state?JSON.stringify([state.profiles,state.subscriptions,state.selected,state.measuring?null:state.latency,state.measuring,state.settings.auto_sort_ping,state.settings.auto_server,state.auto_selecting,state.auto_server_result,state.auto_server_error,state.error,state.subscriptions.map(s=>{const expiry=subscriptionExpiry(s);return expiry?[expiry.status,expiry.status==='soon'?expiry.days:0]:null;})]):'';}
function canCheckHttpSites(){return !!state&&!['connecting','disconnecting'].includes(state.status);}
function updateHttpSites(){
 const button=$('#check-http-sites');
 if(!button)return;
 const pending=!!httpCheck?.pending;
 const customButton=state.platform==='android'?$('#check-custom-site'):null;
 for(const [control,custom] of [[button,false],[customButton,true]]){
  if(!control)continue;
  const checking=pending&&(!!httpCheck.site===custom);
  const label=checking?'Проверяем…':custom?'Проверить':'Проверить HTTP';
  if(control.textContent!==label)control.textContent=label;
  control.disabled=!canCheckHttpSites()||busy||pending;
  control.title=state.status==='connected'?'Проверка по текущим правилам маршрутизации':'Через обычное сетевое подключение без VPN';
  control.setAttribute('aria-busy',String(checking));
 }
 const address=$('#http-site-address');
 if(address)address.readOnly=pending;
 const output=$('#http-site-results');
 const domains=httpCheck?.site?[httpCheck.site]:httpSites;
 const rows=httpCheck?.results??domains.map(domain=>({domain}));
 const items=rows.map(result=>{
  const status=Number.isInteger(result?.status)?result.status:null;
  const milliseconds=result?.milliseconds;
  const text=Number.isFinite(milliseconds)?`${milliseconds.toFixed(1)} мс`:status!==null?`HTTP ${status}`:result?.error==='timeout'?'Тайм-аут':result?.error?'Нет ответа':pending?'…':'—';
  const color=status>=200&&status<300?'good':status>=300&&status<400?'':result?.error||status!==null?'error':'';
  return `<div><dt>${esc(result.domain)}</dt><dd class="${color}">${text}</dd></div>`;
 }).join('');
 if(output.innerHTML!==items)output.innerHTML=items;
}
async function checkHttpSites(site=''){
 if(!canCheckHttpSites()||busy||httpCheck?.pending)return;
 const check={pending:true,site:site.trim(),results:null};
 httpCheck=check;
 updateStatus();
 try{check.results=await rpc('check_http_sites',check.site?{site:check.site}:{});}
 catch(e){if(httpCheck===check){httpCheck=null;toast(typeof e==='string'?e:e.message||'Не удалось проверить сайты.');}}
 finally{check.pending=false;updateStatus();}
}
function updateStatus(){
 if(!state)return;const s=state.status,running=['connected','connecting','disconnecting'].includes(s);
 const updateButton=$('[data-action="check-app-update"]');
 if(updateButton){updateButton.disabled=appUpdateChecking;updateButton.setAttribute('aria-busy',String(appUpdateChecking));}
 for(const button of document.querySelectorAll('[data-action="update-all"], [data-action="update-subscription"]')){
  button.disabled=subscriptionsBusy;button.setAttribute('aria-busy',String(subscriptionsBusy));
 }
 const trayButton=$('[data-action="tray"]');if(trayButton){trayButton.hidden=state.platform!=='windows';trayButton.innerHTML=icon('tray');}
 const activeDns=$('#active-dns');
 if(activeDns){const provider=state.dns_presets?.find(preset=>preset.id===state.active_dns);activeDns.textContent=s==='connected'&&provider?`DNS в этом сеансе · ${provider.label}`:'';}
 $('#status-pill').textContent=state.auto_selecting?'Автоподбор…':statusNames[s]||s;$('#status-pill').className='status-pill '+s;
 if(tab==='home'){
  const connected=s==='connected',result=connected?state.latency[state.selected]:null;
  updateHttpSites();
  const measureButton=$('#measure-selected');measureButton.disabled=!connected||!state.selected||state.measuring||busy;
  measureButton.title=connected?'Измерить задержку подключённого сервера':'Подключите VPN, чтобы проверить задержку';
  const orb=$('.connect-orb'),orbClass='connect-orb '+s;
  if(orb.className!==orbClass)orb.className=orbClass;
  orb.disabled=!state.selected||s==='disconnecting'||busy||(!running&&!!state.auto_selecting);
  const orbLabel=s==='connecting'?'Отменить подключение VPN':s==='disconnecting'?'Отключается…':running?'Отключить VPN':'Подключить VPN';
  orb.setAttribute('aria-label',orbLabel);
  orb.title=orbLabel;
  orb.setAttribute('aria-pressed',String(running));
  $('#stat-up').textContent=bytes(state.stats.upload);$('#stat-down').textContent=bytes(state.stats.download);$('#stat-time').textContent=duration(state.stats.duration);
  const latency=$('#stat-latency');latency.textContent=result?.label||(connected&&state.measuring?'Проверяем…':'—');
  latency.className=result?.error?'error':result?.milliseconds!=null?'good':'';
  measureButton.setAttribute('aria-busy',String(connected&&state.measuring));
  $('#connection-error').innerHTML=state.error?`<div class="error-box">${esc(state.error)} <button class="text-button" data-tab="logs">Открыть журнал →</button></div>`:'';
 }
 if($('#measure-progress'))$('#measure-progress').textContent=state.measuring?`Проверено ${Object.keys(state.latency).length} из ${state.measure_total}`:'';
 if(tab==='logs'&&$('#log-lines'))$('#log-lines').textContent=state.logs.join('\n')||'Записей пока нет.';
}
function accept(value){if(value?.snapshot)value=value.snapshot;if(!value?.profiles)return;const old=lastSignature, previous=state;
 const savedMethod=value.settings?.latency_method;
 if(!previous || savedMethod!==previous.settings?.latency_method)bulkMethod=latencyMethods.some(([key])=>key===savedMethod)?savedMethod:'incy';
 if(state?.status!==value.status||state?.active!==value.active)httpCheck=null;
 state=value;
 if(!$('#view').dataset.ready){$('#view').dataset.ready='1';render();}
 else if(tab!=='settings'&&old!==signature())render();else{
  if(tab==='settings'&&previous&&JSON.stringify([previous.profiles,previous.subscriptions,previous.settings.server_exclusions])!==JSON.stringify([state.profiles,state.subscriptions,state.settings.server_exclusions])){
   const choices=$('#server-exclusions');if(choices)choices.innerHTML=exclusionFields('server');
  }
  if(tab==='settings'&&previous&&['cloudflare_dns','auto_dns'].some(key=>previous.settings[key]!==state.settings[key])){
   const dns=$('#dns-settings');if(dns)dns.innerHTML=dnsSettings();
  }
  if(state.measuring && (tab==='home'||tab==='servers')){
   for(const button of document.querySelectorAll('.select-server[data-key]')){
    const key=button.dataset.key, result=state.latency[key];
    if(previous?.latency[key]?.label===result?.label && previous?.latency[key]?.milliseconds===result?.milliseconds)continue;
    const cell=button.parentElement.querySelector('.latency');
    if(cell){cell.textContent=result?.label||'…';cell.classList.toggle('good',result?.milliseconds!=null);}
   }
  }
  updateStatus();
 }
}
async function action(method,args={}){
 const subscription=['add_subscription','update_subscription','update_all'].includes(method);
 const request=method==='add_subscription'?`add:${args.url}`:'refresh';
 if(subscription?subscriptionRequests.has(request):busy)return;
 if(subscription){subscriptionRequests.add(request);subscriptionsBusy=true;}else busy=true;
 updateStatus();
 try{await flushSettings();const value=await rpc(method,args);accept(value);return value;}catch(e){toast(typeof e==='string'?e:e.message||'Не удалось выполнить действие.');throw e;}finally{if(subscription){subscriptionRequests.delete(request);subscriptionsBusy=subscriptionRequests.size>0;}else busy=false;updateStatus();}
}
function updateSettingsSaveStatus(){
 const status=$('#settings-save-status');if(!status)return;
 const failed=[...settingsDrafts.values()].some(draft=>draft.error);
 status.textContent=failed?'Некоторые настройки не сохранены. Исправьте отмеченные поля.':settingsSaving||settingsTimers.size?'Сохранение…':'Настройки сохраняются автоматически.';
}
function showSettingError(key,message){
 const control=$(`#settings-form [name="${key}"]`)||$(`#sort-form [name="${key}"]`),error=$(`#setting-error-${key}`);
 if(control){if(message)control.setAttribute('aria-invalid','true');else control.removeAttribute('aria-invalid');}
 if(error){error.textContent=message;error.hidden=!message;}
 updateSettingsSaveStatus();
}
function queueSetting(key,draft){queueSettings([[key,draft]]);}
function queueSettings(entries){
 settingsSaving++;updateSettingsSaveStatus();
 // Save patches in order; a newer edit may supersede a patch before it starts.
 settingsSaveQueue=settingsSaveQueue.then(async()=>{
  const current=entries.filter(([key,draft])=>settingsDrafts.get(key)===draft);
  const patch=Object.fromEntries(current.filter(([key,draft])=>JSON.stringify(draft.value)!==JSON.stringify(state.settings[key])).map(([key,draft])=>[key,draft.value]));
  try{
   if(Object.keys(patch).length)accept(await rpc('settings',patch));
   for(const [key,draft] of current)if(settingsDrafts.get(key)===draft){settingsDrafts.delete(key);showSettingError(key,'');}
  }catch(e){
   for(const [key,draft] of current)if(settingsDrafts.get(key)===draft){draft.error=typeof e==='string'?e:e.message||'Не удалось сохранить настройку.';showSettingError(key,draft.error);}
  }
 }).finally(()=>{settingsSaving--;updateSettingsSaveStatus();});
}
function editSetting(control,immediate=false){
 const key=control.name;if(!['settings-form','sort-form'].includes(control.form?.id)||!state||!(key in state.settings))return;
 if(control.id==='dns-exclusion'||control.id==='server-exclusion')return;
 const pending=settingsTimers.get(key);if(pending){clearTimeout(pending.timer);settingsTimers.delete(key);}
 const raw=control.type==='checkbox'?control.checked:control.value;
 const value=key==='bypass_domains'?raw.split(/\r?\n/).map(domain=>domain.trim()).filter(Boolean):typeof state.settings[key]==='number'?Number(raw):raw;
 const draft={raw,value,error:''};
 settingsDrafts.set(key,draft);showSettingError(key,'');
 if(!control.checkValidity()){
  draft.error=control.validationMessage;showSettingError(key,draft.error);return;
 }
 if(immediate)queueSetting(key,draft);
 else settingsTimers.set(key,{draft,timer:setTimeout(()=>{settingsTimers.delete(key);queueSetting(key,draft);},500)});
 updateSettingsSaveStatus();
}
async function flushSettings(){
 let queue;
 do{
  for(const [key,{timer,draft}] of settingsTimers){clearTimeout(timer);settingsTimers.delete(key);queueSetting(key,draft);}
  queue=settingsSaveQueue;await queue;
 }while(settingsTimers.size||queue!==settingsSaveQueue);
}
function openDialog(title,body,submit,label='Добавить',cancelLabel='Отмена'){
 $('#dialog-title').textContent=title;$('#dialog-body').innerHTML=body;$('#dialog-error').textContent='';
 $('#dialog-actions').innerHTML=submit?`<button type="button" class="button" data-action="close-dialog">${esc(cancelLabel)}</button><button class="button primary" type="submit">${esc(label)}</button>`:btn('Готово','close-dialog');dialogSubmit=submit;
 if(!$('#dialog').open)$('#dialog').showModal();
}
function showAppUpdate(){
 if(!pendingAppUpdate||$('#dialog').open||document.hidden)return;
 const update=pendingAppUpdate;pendingAppUpdate=null;
 if(update.version===appUpdatePromptedVersion)return;
 appUpdatePromptedVersion=update.version;
 const android=state.platform==='android';
 openDialog('Доступно обновление',`<p>Вышла версия <strong>${esc(update.version)}</strong>. У вас установлена ${esc(update.current_version)}.</p><p class="helper">${esc(update.asset_name)} · ${bytes(update.size)}</p><p class="muted">Скачивание начнётся в системном браузере. ${android?'После загрузки откройте APK, чтобы обновить приложение.':'После загрузки распакуйте весь ZIP-архив и запустите новую версию приложения.'}</p>`,async()=>{
  await flushSettings();await rpc('download_app_update',{version:update.version});toast('Загрузка обновления открыта в браузере.');
 },'Скачать','Позже');
}
async function checkAppUpdate(manual=false){
 if(!state||!native()||appUpdateChecking||(!manual&&appUpdateCheckedAt!==null&&Date.now()-appUpdateCheckedAt<3600000))return;
 appUpdateChecking=true;appUpdateCheckedAt=Date.now();updateStatus();
 try{
  const update=await rpc('check_app_update');
  if(update&&typeof update.version==='string'&&typeof update.asset_name==='string'){
   if(manual)appUpdatePromptedVersion=null;
   pendingAppUpdate=update;showAppUpdate();
  }else{pendingAppUpdate=null;if(manual)toast('Новых версий для вашей платформы нет.');}
 }catch(e){if(manual)toast(typeof e==='string'?e:e.message||'Не удалось проверить обновление.');}
 finally{appUpdateChecking=false;updateStatus();}
}
function importDialog(){openDialog('Добавить сервер',`<div class="dialog-tabs">${btn('Подписка','subscription','link')}${btn('Вставить серверы','manual','servers',true)}</div><label class="field">Ссылки или JSON<textarea name="text" required placeholder="vless://…&#10;trojan://…&#10;hysteria2://…" spellcheck="false"></textarea></label><p class="helper">Поддерживаются несколько ссылок, Base64-подписки и локальная JSON-конфигурация sing-box.</p>`,async form=>{const result=await action('import',{text:form.get('text')});toast(`Импортировано: ${result.imported}. Отклонено: ${result.rejected.length}. Дубликаты: ${result.duplicates}.`);},'Импортировать');}
const qwdttLink = value => /^\s*(?:lunaris:\/\/import:?\/\/)?qwdtt(?::|%3a)/i.test(value);
function updateSubscriptionKind(){
 const kind=$('#subscription-kind'), url=$('#subscription-url'), help=$('#subscription-help');
 if(!kind||!url||!help)return;
 const qwdtt=kind.value==='qwdtt';
 url.placeholder=qwdtt?'qwdtt://config?…':'https://…';
 help.textContent=qwdtt?'Ссылка добавит локальный профиль qWDTT. Пароль и хеши хранятся в защищённом хранилище.':'Ссылка сохраняется в защищённом хранилище. При добавлении подписка будет загружена.';
}
function subscriptionDialog(url=''){
 const qwdtt=qwdttLink(url);
 openDialog('Добавить подписку',`<div class="dialog-tabs">${btn('Подписка','subscription','link',true)}${btn('Вставить серверы','manual','servers')}</div>
 <label class="field">Тип подписки<select name="kind" id="subscription-kind"><option value="http">HTTP(S)</option><option value="qwdtt" ${qwdtt?'selected':''}>qWDTT</option></select></label>
 <label class="field">Ссылка на подписку<input id="subscription-url" name="url" required value="${esc(url)}" placeholder="${qwdtt?'qwdtt://config?…':'https://…'}" spellcheck="false" autocomplete="off" autocapitalize="none"></label>
 <label class="field">Название (необязательно)<input name="name" placeholder="Определится автоматически" maxlength="120"></label><p class="helper" id="subscription-help"></p>`,async form=>{
  await action('add_subscription',{url:form.get('url'),name:form.get('name'),kind:form.get('kind')});
  toast('Подписка добавлена.');
 });
 updateSubscriptionKind();
}
function appearanceDialog(){
 const theme=document.documentElement.dataset.theme;
 openDialog('Внешний вид',`<p class="field">Оформление</p>
 <div class="theme-choices">${appearanceThemes.map(([id,label])=>`<button type="button" class="theme-choice" data-theme-choice="${id}" aria-pressed="${theme===id}">${label}</button>`).join('')}</div>
 <p class="field appearance-colors-label">Акцентный цвет</p>
 <div class="color-choices">${[['#6750a4','Фиолетовый'],['#167663','Зелёный'],['#336eab','Синий'],['#b75a72','Розовый'],['#ad6d30','Янтарный']].map(([color,label])=>`<button type="button" class="color-choice" style="background:${color}" data-color="${color}" aria-label="${label}"></button>`).join('')}<input type="color" id="accent-color" value="${currentAccent}" aria-label="Свой цвет"></div>
 <label class="field">Цветовая схема<select id="scheme"><option value="system">Как на устройстве</option><option value="light">Светлая</option><option value="dark">Тёмная</option></select></label>
 <label class="field">Анимированные обои<select id="background-mode">${Background.modes.map(([id,label])=>`<option value="${id}" ${appearance.background===id?'selected':''}>${label}</option>`).join('')}</select></label>
 <label class="field wallpaper-intensity" for="background-intensity"><span>Яркость обоев <output id="background-intensity-value" for="background-intensity">${appearance.backgroundIntensity}%</output></span><input type="range" id="background-intensity" min="10" max="100" step="1" value="${appearance.backgroundIntensity}" ${appearance.background==='none'?'disabled':''}></label>
 <p class="helper">Обои сохраняются автоматически. При уменьшении движения в настройках устройства фон становится статичным.</p>`,null);
 $('#scheme').value=appearance.scheme||'system';
}
async function navigate(next){
 if(!nav.some(([id])=>id===next)||(next===tab&&pendingTab===null))return;
 const id=++navigationId;
 pendingTab=next;viewAnimation?.cancel();
 await flushSettings();
 if(id!==navigationId)return;
 const view=$('#view'),direction=nav.findIndex(n=>n[0]===next)>nav.findIndex(n=>n[0]===tab)?1:-1;
 const animate=typeof view.animate==='function'&&!reduceMotion.matches;
 if(animate){
  viewAnimation=view.animate([{opacity:1,transform:'none'},{opacity:0,transform:`translateX(${-direction*12}px) scale(.992)`}],{duration:105,easing:'cubic-bezier(.4,0,1,1)',fill:'forwards'});
  await viewAnimation.finished.catch(()=>{});
  if(id!==navigationId)return;
 }
 tab=next;pendingTab=null;render();view.scrollTop=0;viewAnimation?.cancel();
 view.focus?.({preventScroll:true});
 if(animate&&!reduceMotion.matches)viewAnimation=view.animate([{opacity:0,transform:`translateX(${direction*20}px) scale(.992)`},{opacity:1,transform:'none'}],{duration:320,easing:'cubic-bezier(.18,.82,.22,1)'});
}
document.addEventListener('click',async e=>{
 const target=e.target.closest('button,a');if(!target)return;
 if(target.dataset.tab){await navigate(target.dataset.tab);return;}
 if(target.classList.contains('brand')){e.preventDefault();await navigate('home');return;}
 if(target.dataset.themeChoice){
  appearance.theme=target.dataset.themeChoice;applyAppearance();
  for(const choice of document.querySelectorAll('[data-theme-choice]'))choice.setAttribute('aria-pressed',String(choice===target));
  return;
 }
 if(target.dataset.color){appearance.accent=target.dataset.color;applyAppearance();return;}
 const a=target.dataset.action;
 if(a==='add-exclusion'||a==='remove-exclusion'){
  const kind=target.dataset.kind;
  changeExclusion(kind,a==='add-exclusion'?$(`#${kind}-exclusion`)?.value:target.dataset.id,a==='add-exclusion');return;
 }
 if(a==='check-http-sites'){await checkHttpSites();return;}
 if(a==='check-app-update'){await checkAppUpdate(true);return;}
 if(a==='tray'){try{await flushSettings();await native()('hide_to_tray');}catch(e){toast(typeof e==='string'?e:e.message);}return;}
 if(a==='retry'){try{accept(await rpc('snapshot'));}catch(e){toast(typeof e==='string'?e:e.message);}return;}
 if(['import','manual'].includes(a)){importDialog();return;}if(a==='subscription'){subscriptionDialog();return;}if(a==='appearance'){appearanceDialog();return;}if(a==='close-dialog'){$('#dialog').close();return;}
 try{
 if(a==='toggle')await action('toggle');
 if(a==='select')await action('select',{key:target.dataset.key});
 if(a==='select-auto-server')await action('select_auto_server');
 if(a==='measure')await action(state.measuring?'cancel_measure':'measure',{method:bulkMethod,keys:(tab==='home'?homeProfiles():visibleProfiles()).map(p=>p.key)});
 if(a==='measure-selected')await action('measure',{selected:true});
 if(a==='update-all')await action('update_all');
 if(a==='update-subscription')await action('update_subscription',{id:target.dataset.id});
 if(a==='remove-subscription'||a==='remove-profile'){
  const subscription=a==='remove-subscription';const id=target.dataset.id,key=target.dataset.key;
  openDialog(subscription?'Удалить подписку?':'Удалить сервер?',`<p class="muted">${subscription?'Подписка и её серверы будут удалены.':'Сервер будет удалён из приложения.'} Активное подключение к удаляемому серверу будет остановлено.</p>`,async()=>{await action(subscription?'remove_subscription':'remove_profile',subscription?{id}:{key});},'Удалить');
 }
 }catch{/* action already displayed a safe error */}
});
document.addEventListener('input',e=>{
 if(e.target.form?.id==='settings-form'&&e.target.type!=='checkbox'&&e.target.tagName!=='SELECT')editSetting(e.target);
 if(e.target.id==='search'){search=e.target.value;$('#server-list').innerHTML=serverRows(visibleProfiles());}
 if(e.target.id==='accent-color'){appearance.accent=e.target.value;applyAppearance();}
 if(e.target.id==='background-intensity'){appearance.backgroundIntensity=Number(e.target.value);applyAppearance();}
 if(e.target.id==='http-site-address'){
  httpSiteAddress=e.target.value;
  if(httpCheck?.site&&!httpCheck.pending){httpCheck=null;updateHttpSites();}
 }
 if(e.target.id==='subscription-url'){
  const value=e.target.value.trim();
  if(qwdttLink(value))$('#subscription-kind').value='qwdtt';
  else if(/^(https?:\/\/|lunaris:\/\/)/i.test(value))$('#subscription-kind').value='http';
  updateSubscriptionKind();
 }
});
document.addEventListener('change',e=>{
 editSetting(e.target,true);
 if(e.target.id==='source-filter'){source=e.target.value;$('#server-list').innerHTML=serverRows(visibleProfiles());}
 if(e.target.id==='bulk-method')bulkMethod=e.target.value;
 if(e.target.id==='dns-preset')selectDnsPreset(e.target.value);
 if(e.target.id==='scheme'){appearance.scheme=e.target.value;applyAppearance();}
 if(e.target.id==='background-mode'){appearance.background=e.target.value;applyAppearance();}
 if(e.target.id==='subscription-kind')updateSubscriptionKind();
});
$('#dialog-form').addEventListener('submit',async e=>{e.preventDefault();if(!dialogSubmit)return;const buttons=[...$('#dialog-actions').querySelectorAll('button')];buttons.forEach(b=>b.disabled=true);try{await dialogSubmit(new FormData(e.target));$('#dialog').close();}catch(err){$('#dialog-error').textContent=typeof err==='string'?err:err.message||'Не удалось выполнить действие.';}finally{buttons.forEach(b=>b.disabled=false);}});
document.addEventListener('submit',e=>{
 if(e.target.id==='settings-form'){e.preventDefault();flushSettings();}
 if(e.target.id==='http-site-form'){
  e.preventDefault();
  httpSiteAddress=$('#http-site-address')?.value??httpSiteAddress;
  return checkHttpSites(httpSiteAddress);
 }
});
$('.header-right [data-action="appearance"]').innerHTML=icon('moon');render();
let lastLinkPoll=0;
async function poll(){
 try{
  if(!busy)accept(await rpc('snapshot'));
  if(state&&!startupSeen){startupSeen=true;checkAppUpdate();if(!state.profiles.length&&!state.subscriptions.length&&!$('#dialog').open)subscriptionDialog();}
  if(state)showAppUpdate();
  if(state&&!busy&&!$('#dialog').open&&Date.now()-lastLinkPoll>5000){lastLinkPoll=Date.now();const link=await rpc('take_import_link');if(link)subscriptionDialog(link);}
 }catch(e){if(!state){$('#status-pill').textContent='Недоступно';$('#view').innerHTML=`<div class="empty">${icon('shield')}<h3>${native()?'Не удалось открыть приложение':'Предпросмотр интерфейса'}</h3><p>${esc(typeof e==='string'?e:e.message)}</p>${btn('Повторить','retry','refresh',true)}</div>`;}}
 finally{setTimeout(poll,1200);}
}
document.addEventListener('visibilitychange',()=>{if(document.hidden)flushSettings();else if(state){checkAppUpdate();showAppUpdate();if(!busy)rpc('snapshot').then(accept).catch(()=>{});}});
window.addEventListener('pagehide',()=>{flushSettings();});
if(window.__TAURI__?.event?.listen){
 window.__TAURI__.event.listen('desktop-navigate',event=>{navigate(event.payload);}).catch(()=>{});
 window.__TAURI__.event.listen('desktop-error',event=>{toast(event.payload);}).catch(()=>{});
}
poll();
