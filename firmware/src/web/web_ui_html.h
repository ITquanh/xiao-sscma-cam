#pragma once

#include <pgmspace.h>

// Lightweight Chinese Web Fallback UI (supports plain HTTP via pure-JS HMAC-SHA256)
static const char kWebUiHtml[] PROGMEM = R"rawliteral(<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>XIAO-AI-Cam 管理后台</title>
<style>
:root{--bg:#0f172a;--card:#1e293b;--fg:#e2e8f0;--mut:#94a3b8;--acc:#38bdf8;--ok:#22c55e;--err:#ef4444}
*{box-sizing:border-box}body{margin:0;font-family:system-ui,-apple-system,sans-serif;background:var(--bg);color:var(--fg);padding:14px}
.wrap{max-width:860px;margin:0 auto}.card{background:var(--card);border-radius:14px;padding:16px;margin-bottom:14px;border:1px solid #334155}
h1,h2{margin:0 0 10px;font-size:18px}button{background:var(--acc);color:#0f172a;border:0;border-radius:9px;padding:9px 14px;font-weight:600;cursor:pointer;margin:4px 4px 4px 0}
button.sec{background:#334155;color:var(--fg)}button.red{background:var(--err);color:#fff}
input,select{width:100%;padding:9px;border-radius:8px;border:1px solid #475569;background:#0f172a;color:var(--fg);margin:4px 0 10px}
.grid{display:grid;grid-template-columns:repeat(auto-fill,minmax(135px,1fr));gap:10px}
.tile{background:#0f172a;border-radius:10px;overflow:hidden;border:1px solid #334155}.tile img{width:100%;height:110px;object-fit:cover;display:block}
.tile .cap{padding:6px;font-size:12px;color:var(--mut);word-break:break-all}.row{display:flex;flex-wrap:wrap;gap:8px;align-items:center}
.tabs button.active{background:#0ea5e9;color:#fff}.hide{display:none}.badge{display:inline-block;padding:2px 8px;border-radius:99px;font-size:12px;background:#334155}
audio{width:100%;margin-top:6px}
</style>
</head>
<body>
<div class="wrap">
  <div class="card row" style="justify-content:space-between">
    <div><h1>XIAO-AI-Cam 无线备用控制台</h1><div id="sub" style="font-size:12px;color:var(--mut)">请先使用认证口令登录（推荐搭配原生安卓 App 使用）</div></div>
    <button id="btnOut" class="sec hide" onclick="logout()">退出登录</button>
  </div>

  <div id="loginBox" class="card">
    <h2>安全认证登录（HMAC-SHA256）</h2>
    <input id="pin" type="password" placeholder="输入设备认证口令（初始 847874）" value="">
    <button onclick="doLogin()">登录</button>
    <div id="loginErr" style="color:var(--err);font-size:13px;margin-top:6px"></div>
  </div>

  <div id="appBox" class="hide">
    <div class="tabs row" style="margin-bottom:12px">
      <button id="t0" class="active" onclick="tab(0)">状态与控制</button>
      <button id="t1" onclick="tab(1)">无线相册</button>
      <button id="t2" onclick="tab(2)">WAV 录音</button>
      <button id="t3" onclick="tab(3)">模型与告警</button>
    </div>

    <div id="p0" class="card">
      <div id="stInfo" style="font-size:13px;line-height:1.7">加载中...</div>
      <div class="row" style="margin-top:10px">
        <button onclick="refreshStatus()">刷新状态</button>
        <button onclick="takeSnap()">高清拍照存SD</button>
        <button onclick="toggleRec()" id="btnRec">开始录音</button>
        <button class="sec" onclick="testAlert()">测试微信告警</button>
      </div>
      <div style="margin-top:10px"><img id="prevImg" style="max-width:100%;border-radius:10px;display:none"></div>
      <button class="sec" onclick="loadPreview()">刷新实时预览图</button>
    </div>

    <div id="p1" class="card hide">
      <div class="row"><button onclick="loadPhotos(false)">全部照片</button><button class="sec" onclick="loadPhotos(true)">仅 AI 抓拍</button><span id="phCount" class="badge">0</span></div>
      <div id="phGrid" class="grid" style="margin-top:10px"></div>
    </div>

    <div id="p2" class="card hide">
      <div class="row"><button onclick="loadAudios()">刷新录音</button><span id="auCount" class="badge">0</span></div>
      <div id="auList" style="margin-top:10px"></div>
    </div>

    <div id="p3" class="card hide">
      <h2>上传 SSCMA .tflite 模型到 SD 卡</h2>
      <input id="mdlFile" type="file" accept=".tflite">
      <button onclick="uploadModel()">上传模型</button>
      <div id="mdlList" style="margin-top:10px;font-size:13px"></div>
      <hr style="border-color:#334155;margin:14px 0">
      <h2>快速切换场景 / 电源模式</h2>
      <div class="row">
        <button onclick="setScene('face')">人脸/人形</button>
        <button onclick="setScene('gesture')">手势识别</button>
        <button onclick="setScene('dual')">双模巡检</button>
        <button class="sec" onclick="setPower('A')">模式A全速</button>
        <button class="sec" onclick="setPower('B')">模式B值守</button>
        <button class="sec" onclick="setPower('C')">模式C深睡</button>
      </div>
    </div>
  </div>
</div>
<script>
// Minimal pure-JS SHA-256 & HMAC-SHA256 so plain LAN HTTP works on every mobile browser
function sha256(bytes){
  const K=[0x428a2f98,0x71374491,0xb5c0fbcf,0xe9b5dba5,0x3956c25b,0x59f111f1,0x923f82a4,0xab1c5ed5,0xd807aa98,0x12835b01,0x243185be,0x550c7dc3,0x72be5d74,0x80deb1fe,0x9bdc06a7,0xc19bf174,0xe49b69c1,0xefbe4786,0x0fc19dc6,0x240ca1cc,0x2de92c6f,0x4a7484aa,0x5cb0a9dc,0x76f988da,0x983e5152,0xa831c66d,0xb00327c8,0xbf597fc7,0xc6e00bf3,0xd5a79147,0x06ca6351,0x14292967,0x27b70a85,0x2e1b2138,0x4d2c6dfc,0x53380d13,0x650a7354,0x766a0abb,0x81c2c92e,0x92722c85,0xa2bfe8a1,0xa81a664b,0xc24b8b70,0xc76c51a3,0xd192e819,0xd6990624,0xf40e3585,0x106aa070,0x19a4c116,0x1e376c08,0x2748774c,0x34b0bcb5,0x391c0cb3,0x4ed8aa4a,0x5b9cca4f,0x682e6ff3,0x748f82ee,0x78a5636f,0x84c87814,0x8cc70208,0x90befffa,0xa4506ceb,0xbef9a3f7,0xc67178f2];
  let H=[0x6a09e667,0xbb67ae85,0x3c6ef372,0xa54ff53a,0x510e527f,0x9b05688c,0x1f83d9ab,0x5be0cd19];
  const l=bytes.length,m=new Uint8Array(((l+9+63)>>6)<<6);m.set(bytes);m[l]=0x80;
  const dv=new DataView(m.buffer);dv.setUint32(m.length-4,(l*8)>>>0,false);dv.setUint32(m.length-8,Math.floor(l/536870912),false);
  const w=new Uint32Array(64),r=(x,n)=>(x>>>n)|(x<<(32-n));
  for(let o=0;o<m.length;o+=64){
    for(let i=0;i<16;i++)w[i]=dv.getUint32(o+i*4,false);
    for(let i=16;i<64;i++)w[i]=(w[i-16]+(r(w[i-15],7)^r(w[i-15],18)^(w[i-15]>>>3))+w[i-7]+(r(w[i-2],17)^r(w[i-2],19)^(w[i-2]>>>10)))>>>0;
    let [a,b,c,d,e,f,g,h]=H;
    for(let i=0;i<64;i++){
      const t1=(h+(r(e,6)^r(e,11)^r(e,25))+((e&f)^(~e&g))+K[i]+w[i])>>>0;
      const t2=((r(a,2)^r(a,13)^r(a,22))+((a&b)^(a&c)^(b&c)))>>>0;
      h=g;g=f;f=e;e=(d+t1)>>>0;d=c;c=b;b=a;a=(t1+t2)>>>0;
    }
    H=[H[0]+a,H[1]+b,H[2]+c,H[3]+d,H[4]+e,H[5]+f,H[6]+g,H[7]+h].map(v=>v>>>0);
  }
  const out=new Uint8Array(32),od=new DataView(out.buffer);H.forEach((v,i)=>od.setUint32(i*4,v,false));return out;
}
function hmacHex(kStr,mStr){
  const enc=new TextEncoder();let k=enc.encode(kStr);if(k.length>64)k=sha256(k);
  const kp=new Uint8Array(64);kp.set(k);
  const ip=kp.map(b=>b^0x36),op=kp.map(b=>b^0x5c),mb=enc.encode(mStr);
  const inn=new Uint8Array(64+mb.length);inn.set(ip);inn.set(mb,64);const ih=sha256(inn);
  const out=new Uint8Array(96);out.set(op);out.set(ih,64);
  return Array.from(sha256(out)).map(b=>b.toString(16).padStart(2,'0')).join('');
}
let TOK=localStorage.getItem('xiao_tok')||'',isRec=false;
async function api(u,opt={}){
  opt.headers=Object.assign({'Authorization':'Bearer '+TOK},opt.headers||{});
  const r=await fetch(u,opt);if(r.status===401){logout();throw new Error('401');}return r.json();
}
async function doLogin(){
  const p=document.getElementById('pin').value.trim();
  const c=await (await fetch('/api/auth/challenge')).json();
  const h=hmacHex(p,c.nonce);
  const r=await (await fetch('/api/auth/login',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({nonce:c.nonce,hmac:h})})).json();
  if(r.ok){TOK=r.token;localStorage.setItem('xiao_tok',TOK);showApp();}else{document.getElementById('loginErr').textContent='认证失败'+(r.lockedSec?('，已锁定 '+r.lockedSec+' 秒'):'');}
}
function logout(){TOK='';localStorage.removeItem('xiao_tok');document.getElementById('appBox').classList.add('hide');document.getElementById('btnOut').classList.add('hide');document.getElementById('loginBox').classList.remove('hide');}
function showApp(){document.getElementById('loginBox').classList.add('hide');document.getElementById('appBox').classList.remove('hide');document.getElementById('btnOut').classList.remove('hide');refreshStatus();}
function tab(i){[0,1,2,3].forEach(k=>{document.getElementById('p'+k).classList.toggle('hide',k!==i);document.getElementById('t'+k).classList.toggle('active',k===i);});if(i===1)loadPhotos(false);if(i===2)loadAudios();if(i===3)loadModels();}
async function refreshStatus(){
  try{const s=await api('/api/status');isRec=s.audio.recording;
    document.getElementById('btnRec').textContent=isRec?'停止录音':'开始录音';
    document.getElementById('stInfo').innerHTML=`IP: <b>${s.wifi.ip}</b> | 电源模式: <b>${s.powerMode}</b> | 场景: <b>${s.ai.scene}</b> | 模型: <b>${s.ai.loaded?s.ai.modelType:'未加载'}</b> (${s.ai.inferenceMs}ms)<br>SD: 已用 ${s.sd.usedMb}/${s.sd.totalMb} MB (剩 ${s.sd.freeMb} MB) | 照片 ${s.sd.photos} 张 | 录音 ${s.sd.audios} 段 | PSRAM剩余 ${Math.round(s.mem.freePsram/1024)} KB`;
  }catch(e){}
}
async function loadPreview(){const img=document.getElementById('prevImg');img.src='/api/preview?token='+encodeURIComponent(TOK)+'&t='+Date.now();img.style.display='block';}
async function takeSnap(){const r=await api('/api/snapshot',{method:'POST'});alert(r.ok?('已保存高清图: '+r.file):'抓拍失败');refreshStatus();}
async function toggleRec(){await api('/api/audio/record',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({on:!isRec})});refreshStatus();}
async function testAlert(){const r=await api('/api/notify/test',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({withPhoto:true})});alert('告警结果: '+JSON.stringify(r));}
async function loadPhotos(ai){
  const r=await api('/api/photos?page=1&size=36&filter='+(ai?'ai':'all'));
  document.getElementById('phCount').textContent=r.total+' 张';
  document.getElementById('phGrid').innerHTML=r.items.map(it=>`<div class="tile"><a target="_blank" href="/media/photos/${it.name}?token=${encodeURIComponent(TOK)}"><img loading="lazy" src="/media/photos/${it.name}?token=${encodeURIComponent(TOK)}"></a><div class="cap">${it.name} (${Math.round(it.size/1024)}KB)</div></div>`).join('');
}
async function loadAudios(){
  const r=await api('/api/audio?page=1&size=30');
  document.getElementById('auCount').textContent=r.total+' 段';
  document.getElementById('auList').innerHTML=r.items.map(it=>`<div class="card" style="padding:10px;margin-bottom:8px"><b>${it.name}</b> <span class="badge">${Math.round(it.size/1024)} KB</span> <a style="color:var(--acc);margin-left:8px" href="/media/audio/${it.name}?token=${encodeURIComponent(TOK)}" download>下载</a><audio controls preload="none" src="/media/audio/${it.name}?token=${encodeURIComponent(TOK)}"></audio></div>`).join('');
}
async function loadModels(){const r=await api('/api/models');document.getElementById('mdlList').innerHTML='当前模型: <b>'+(r.loadedPath||'未加载')+'</b><br>SD 卡 /models/: '+(r.items.map(x=>x.name+' ('+Math.round(x.size/1024)+'KB)').join(', ')||'空');}
async function uploadModel(){const f=document.getElementById('mdlFile').files[0];if(!f)return;const fd=new FormData();fd.append('file',f,f.name);const r=await api('/api/models/upload',{method:'POST',body:fd});alert(JSON.stringify(r));loadModels();}
async function setScene(s){await api('/api/models/switch',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({scene:s})});refreshStatus();}
async function setPower(m){await api('/api/power',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({mode:m})});refreshStatus();}
if(TOK)showApp();
</script>
</body>
</html>)rawliteral";
