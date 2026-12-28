'use strict';
const {test}=require('node:test');
const assert=require('node:assert/strict');
const fs=require('node:fs');
const path=require('node:path');
const vm=require('node:vm');

function harness(platform='windows',request=()=>{},profiles=[]){
 const handlers=new Map(),elements=new Map(),calls=[],timers=new Map();
 const element=()=>({dataset:{ready:'1'},style:{setProperty(){}},classList:{add(){},remove(){}},
  attributes:{},addEventListener(){},setAttribute(k,v){this.attributes[k]=v;},removeAttribute(k){delete this.attributes[k];}});
 const query=s=>{if(!elements.has(s))elements.set(s,element());return elements.get(s);};
 const saved={mode:'proxy',core:'mihomo',bypass_domains:[],bypass_russian_domains:false,
  cloudflare_dns:true,auto_dns:false,dns_exclusions:[],auto_server:false,keep_working_auto_server:false,auto_server_minutes:10,server_exclusions:[],
  dns_server:'9.9.9.9',bootstrap_dns:'9.9.9.9',dns_tls_name:'dns.quad9.net'};
 const dns_presets=[
  {id:'cloudflare',label:'Cloudflare DNS',dns_server:'1.1.1.1',dns_tls_name:'cloudflare-dns.com'},
  {id:'quad9',label:'Quad9 DNS',dns_server:'9.9.9.9',dns_tls_name:'dns.quad9.net'},
  {id:'yandex_quad9',label:'Яндекс + Quad9',dns_server:'9.9.9.9',bootstrap_dns:'77.88.8.8',dns_tls_name:'dns.quad9.net',manual_only:true}
 ];
 const snapshot=()=>({platform,settings:{...saved},status:'disconnected',profiles,dns_presets,subscriptions:[],cores:{},latency:{},logs:[],stats:{upload:0,download:0,duration:0}});
 const context=vm.createContext({
  document:{documentElement:element(),querySelector:query,querySelectorAll:()=>[],
   addEventListener:(type,fn)=>handlers.set(type,fn)},
  window:{addEventListener(){},__TAURI__:{core:{invoke:async(_,{method,args})=>{
   if(method==='snapshot')return new Promise(()=>{});
   calls.push({method,args:structuredClone(args)});
   const response=await request(args,method);
   if(method==='check_http_sites')return response;
   if(method==='settings')Object.assign(saved,structuredClone(args));
   return snapshot();
  }}}},
  Background:{modes:[['none','Нет']],set(){}},
  localStorage:{getItem(){return null;},setItem(){}},matchMedia:()=>({matches:false,addEventListener(){}}),
  setTimeout:(fn,delay)=>{const id={};timers.set(id,{fn,delay});return id;},clearTimeout:id=>timers.delete(id)
 });
 vm.runInContext(fs.readFileSync(path.join(__dirname,'../ui/app.js'),'utf8'),context);
 context.initial=snapshot();
 const run=code=>vm.runInContext(code,context);
 run("state=initial;tab='settings'");
 const field=Object.assign(query('#settings-form [name="bypass_domains"]'),{
  name:'bypass_domains',type:'textarea',tagName:'TEXTAREA',form:{id:'settings-form'},value:'',checkValidity:()=>true
 });
 return {run,saved,calls,field,elements,query,emit:(type,target=field)=>handlers.get(type)({target,preventDefault(){}}),flush:()=>run('flushSettings()')};
}

test('connection starts collapsed and all bypass settings live in Routing on both platforms',()=>{
 for(const platform of ['windows','android']){
  const ui=harness(platform),html=ui.run('settings()');
  const sections=[...html.matchAll(/<details\b([^>]*)>(.*?)<\/details>/gs)];
  const connection=sections.find(([, ,body])=>body.includes('Подключение</summary>'));
  const routing=sections.find(([, ,body])=>body.includes('Маршрутизация</summary>'));
  assert.ok(connection);assert.ok(routing);
  assert.match(connection[2], /value="sing-box"[^>]*>sing-box \/ Xray</);
  assert.match(connection[2], /value="sing-box-only"[^>]*>sing-box</);
  assert.doesNotMatch(connection[2], /value="xray"/);
  assert.doesNotMatch(connection[1],/\bopen\b/);
  assert.doesNotMatch(connection[2],/bypass_/);
  assert.match(routing[2],/name="bypass_russian_domains"/);
  assert.match(routing[2],/<textarea name="bypass_domains"/);
  assert.match(routing[2],/все его поддомены/);
 }
});

test('Android offers the same one-click site presets as Windows and a custom site',async()=>{
 const ui=harness('android',({site},method)=>method==='check_http_sites'
  ?[{domain:site?'phone.example':'yandex.ru',status:200,milliseconds:12.34}]:undefined);
 assert.match(ui.run('home()'),/<form class="connection-sites-mobile" id="http-site-form">/);
 assert.doesNotMatch(harness().run('home()'),/id="http-site-form"/);
 ui.run("tab='home';updateStatus()");
 const results=ui.query('#http-site-results');
 for(const domain of ['yandex.ru','youtube.com','google.com','github.com']){
  assert.ok(results.innerHTML.includes(`<dt>${domain}</dt><dd class="">—</dd>`));
 }
 await ui.emit('click',{closest:()=>({dataset:{action:'check-http-sites'},classList:{contains:()=>false}})});
 assert.deepEqual(ui.calls.at(-1),{method:'check_http_sites',args:{}});
 assert.match(results.innerHTML,/<dt>yandex\.ru<\/dt>/);
 const address=Object.assign(ui.query('#http-site-address'),{id:'http-site-address',value:' phone.example/path '});
 ui.emit('input',address);
 const submit=()=>ui.emit('submit',{id:'http-site-form'});
 await submit();
 assert.deepEqual(ui.calls.at(-1),{method:'check_http_sites',args:{site:'phone.example/path'}});
 assert.match(results.innerHTML,/<dt>phone\.example<\/dt>/);
 assert.match(results.innerHTML,/12\.3 мс/);
 address.value='';ui.emit('input',address);await submit();
 assert.deepEqual(ui.calls.at(-1),{method:'check_http_sites',args:{}});
 assert.match(results.innerHTML,/<dt>yandex\.ru<\/dt>/);
});

test('the auto row selects automatic mode and reports its winner in both server lists',async()=>{
 for(const platform of ['windows','android']){
  const ui=harness(platform,undefined,[
   {key:'manual',name:'Manual VPN',protocol:'trojan'},
   {key:'fast',name:'<Fast VPN>',protocol:'trojan'},
  ]);
  ui.run("tab='servers';state.selected='manual'");
  assert.match(ui.run('servers()'),/data-action="select-auto-server" aria-pressed="false"/);
  await ui.emit('click',{closest:()=>({dataset:{action:'select-auto-server'},classList:{contains:()=>false}})});
  assert.deepEqual(ui.calls.at(-1),{method:'select_auto_server',args:{}});
  ui.run('accept({...state,settings:{...state.settings,auto_server:true},auto_selecting:true})');
  assert.match(ui.query('#view').innerHTML,/Подбираем сервер…/);
  ui.run("accept({...state,selected:'fast',auto_selecting:false,auto_server_result:'fast'})");
  assert.match(ui.query('#view').innerHTML,/Выбран · &lt;Fast VPN&gt;/);
  assert.match(ui.run('home()'),/Выбран · &lt;Fast VPN&gt;/);
  assert.match(ui.run('servers()'),/data-action="select-auto-server" aria-pressed="true"/);
  assert.match(ui.run('servers()'),/data-key="fast" aria-pressed="false"/);
 }
});

test('domain lines autosave as a list, restore, delete and clear without duplicate writes',async()=>{
 for(const platform of ['windows','android']){
  const ui=harness(platform);
  ui.field.value=' example.com \r\n\nпример.рф\n';ui.emit('input');
  assert.equal(ui.calls.length,0);
  await ui.flush();
  assert.deepEqual(ui.calls[0],{method:'settings',args:{bypass_domains:['example.com','пример.рф']}});
  assert.match(ui.run('settings()'),/>example.com\nпример.рф<\/textarea>/);
  ui.emit('change');await ui.flush();assert.equal(ui.calls.length,1);
  ui.field.value='пример.рф';ui.emit('change');await ui.flush();
  assert.deepEqual(ui.saved.bypass_domains,['пример.рф']);
  ui.field.value='\n  \n';ui.emit('change');await ui.flush();
  assert.deepEqual(ui.saved.bypass_domains,[]);
 }
});

test('rejected domains keep the draft and show an error until corrected',async()=>{
 const ui=harness('windows',args=>{if(args.bypass_domains?.includes('https://bad.test'))throw Error('Введите домен без ссылки.');});
 ui.field.value='https://bad.test';ui.emit('change');await ui.flush();
 assert.deepEqual(ui.saved.bypass_domains,[]);
 assert.equal(ui.field.attributes['aria-invalid'],'true');
 assert.match(ui.run('settings()'),/>https:\/\/bad.test<\/textarea>/);
 assert.match(ui.elements.get('#setting-error-bypass_domains').textContent,/Введите домен/);
 ui.field.value='good.test';ui.emit('change');await ui.flush();
 assert.deepEqual(ui.saved.bypass_domains,['good.test']);
 assert.equal(ui.field.attributes['aria-invalid'],undefined);
});

test('a newer domain draft wins during an in-flight save and HTML is escaped',async()=>{
 let release;const pending=new Promise(resolve=>release=resolve);
 const ui=harness('windows',async args=>{if(args.bypass_domains?.includes('first.test'))await pending;});
 ui.field.value='first.test';ui.emit('change');await new Promise(setImmediate);
 ui.field.value='latest.test';ui.emit('change');release();await ui.flush();
 assert.deepEqual(ui.saved.bypass_domains,['latest.test']);
 ui.field.value='</textarea><script>bad()</script>';ui.emit('input');
 const html=ui.run('settings()');
 assert.doesNotMatch(html,/<script>bad/);
 assert.match(html,/&lt;\/textarea&gt;&lt;script&gt;bad/);
});

test('switching DNS presets saves the complete profile and distinguishes the bootstrap IP',async()=>{
 for(const platform of ['windows','android']){
  const ui=harness(platform);
  assert.equal(ui.run("exclusionOptions('dns').has('yandex_quad9')"),false);
  for(const [id,bootstrap] of [['yandex_quad9','77.88.8.8'],['quad9','9.9.9.9']]){
   ui.emit('change',{id:'dns-preset',value:id});
   await ui.flush();
   assert.equal(ui.saved.dns_server,'9.9.9.9');
   assert.equal(ui.saved.bootstrap_dns,bootstrap);
   assert.equal(ui.saved.dns_tls_name,'dns.quad9.net');
   assert.equal(ui.run('dnsPreset()'),id);
  }
 }
});

test('Cloudflare switch filters manual and automatic DNS choices without clearing exclusions',async()=>{
 for(const platform of ['windows','android']){
  const ui=harness(platform);
  const set=async(name,checked)=>{
   ui.emit('change',{name,type:'checkbox',checked,form:{id:'settings-form'},checkValidity:()=>true});
   await ui.flush();
  };
  assert.match(ui.run('dnsSettings()'),/Включить Cloudflare DNS/);
  ui.run("changeExclusion('dns','quad9',true)");
  await set('cloudflare_dns',false);
  assert.equal(ui.saved.cloudflare_dns,false);
  assert.doesNotMatch(ui.query('#dns-settings').innerHTML,/value="cloudflare"/);
  assert.equal(ui.run("exclusionOptions('dns').has('cloudflare')"),false);
  await set('cloudflare_dns',true);
  assert.match(ui.query('#dns-settings').innerHTML,/value="cloudflare"/);
  await set('auto_dns',true);
  assert.doesNotMatch(ui.query('#dns-settings').innerHTML,/id="dns-preset"/);
  assert.match(ui.query('#dns-settings').innerHTML,/name="bootstrap_dns"/);
  assert.deepEqual(ui.saved.dns_exclusions,['quad9']);
 }
});

test('keeping a working server can be toggled independently of the recheck interval',async()=>{
 for(const platform of ['windows','android']){
  const ui=harness(platform);
  const name='keep_working_auto_server';
  assert.match(ui.run('settings()'),/type="checkbox" name="keep_working_auto_server"/);
  for(const checked of [true,false]){
   ui.emit('change',{name,type:'checkbox',checked,form:{id:'settings-form'},checkValidity:()=>true});
   await ui.flush();
   assert.deepEqual(ui.calls.at(-1),{method:'settings',args:{[name]:checked}});
   assert.equal(/name="keep_working_auto_server"[^>]*checked/.test(ui.run('settings()')),checked);
  }
 }
});

test('server recheck interval is saved as minutes independently of subscription updates',async()=>{
 for(const platform of ['windows','android']){
  const ui=harness(platform);
  assert.match(ui.run('settings()'),/name="auto_server_minutes" type="number" value="10"[^>]*min="1" max="10080"/);
  ui.emit('change',{name:'auto_server_minutes',type:'number',value:'3',form:{id:'settings-form'},checkValidity:()=>true});
  await ui.flush();
  assert.deepEqual(ui.calls.at(-1),{method:'settings',args:{auto_server_minutes:3}});
  assert.match(ui.run('settings()'),/name="auto_server_minutes" type="number" value="3"/);
 }
});

test('DNS and server autoselection exclusions use separate saved lists on both platforms',async()=>{
 for(const platform of ['windows','android']){
  const ui=harness(platform,undefined,[{key:'server-id',name:'<VPN>',protocol:'trojan'}]);
  const html=ui.run('settings()');
  assert.match(html,/name="auto_dns"/);
  assert.match(html,/name="auto_server"/);
  assert.match(html,/<option value="quad9" selected>Quad9 DNS/);
  assert.match(html,/&lt;VPN&gt; · Вручную · TROJAN/);
  for(const name of ['auto_dns','auto_server']){
   ui.emit('change',{name,type:'checkbox',checked:true,form:{id:'settings-form'},checkValidity:()=>true});
   await ui.flush();assert.equal(ui.saved[name],true);
  }
  const click=(action,kind,id)=>ui.emit('click',{closest:()=>({dataset:{action,kind,id},classList:{contains:()=>false}})});
  for(const [kind,id] of [['dns','quad9'],['server','server-id']]){
   const picker=Object.assign(ui.query(`#${kind}-exclusion`),{id:`${kind}-exclusion`,name:`${kind}_exclusions`,value:id,form:{id:'settings-form'}});
   ui.emit('change',picker);await ui.flush();
   assert.deepEqual(ui.saved[`${kind}_exclusions`],[]);
   await click('add-exclusion',kind);await ui.flush();
   assert.deepEqual(ui.saved[`${kind}_exclusions`],[id]);
   assert.match(ui.run(`exclusionFields('${kind}')`),/data-action="remove-exclusion"/);
  }
  await click('remove-exclusion','dns','quad9');await ui.flush();
  assert.deepEqual(ui.saved.dns_exclusions,[]);
  assert.deepEqual(ui.saved.server_exclusions,['server-id']);
  ui.run(`accept({...state,
    profiles:[{key:'updated-id',name:'Обновлённый VPN',protocol:'qwdtt'}],
    settings:{...state.settings,server_exclusions:['updated-id']}
  })`);
  const updated=ui.query('#server-exclusions').innerHTML;
  assert.match(updated,/Обновлённый VPN · Вручную · QWDTT/);
  assert.match(updated,/data-id="updated-id"/);
  assert.doesNotMatch(updated,/Нет в текущем списке/);
 }
});

test('qWDTT links choose the local subscription type and submit it to the backend',async()=>{
 for(const platform of ['windows','android']){
  const ui=harness(platform);
  const dialog=ui.query('#dialog');dialog.showModal=()=>{dialog.open=true;};
  ui.run('subscriptionDialog()');
  const form=ui.query('#dialog-body').innerHTML;
  assert.match(form,/<option value="http">HTTP\(S\)<\/option>/);
  assert.match(form,/<option value="qwdtt"[^>]*>qWDTT<\/option>/);
  const link='qwdtt://config?name=Fixture&peer=192.0.2.1%3A56000&hashes=fixture&pass=synthetic';
  for(const wrapped of ['lunaris://import://'+link,'lunaris://import//'+link,'lunaris://import://'+encodeURIComponent(link)]){
   ui.run(`subscriptionDialog(${JSON.stringify(wrapped)})`);
   assert.match(ui.query('#dialog-body').innerHTML,/<option value="qwdtt" selected>/);
  }
  const url=Object.assign(ui.query('#subscription-url'),{id:'subscription-url',value:link});
  ui.emit('input',url);
  assert.equal(ui.query('#subscription-kind').value,'qwdtt');
  assert.equal(url.placeholder,'qwdtt://config?…');
  await ui.run(`dialogSubmit(new Map([['kind','qwdtt'],['url',${JSON.stringify(link)}],['name','']]))`);
  assert.deepEqual(ui.calls.at(-1),{method:'add_subscription',args:{kind:'qwdtt',url:link,name:''}});
  ui.run("state.subscriptions=[{id:'qwdtt-id',name:'Fixture',kind:'qwdtt',count:1}]");
  const card=ui.run('subscriptions()');
  assert.match(card,/qWDTT · Локальный профиль/);
  assert.doesNotMatch(card,/data-action="update-subscription"|qwdtt:\/\//);
 }
});
