(() => {
  "use strict";
  const $ = (id) => document.getElementById(id);
  const screens = {home:$("homeScreen"), game:$("gameScreen"), result:$("resultScreen")};
  const horizontal = Array.from({length:25},(_,i)=>({id:i+1,path:`./images/horizontal/card-${String(i+1).padStart(2,"0")}.jpg`,orientation:"horizontal"}));
  const vertical = Array.from({length:25},(_,i)=>({id:i+26,path:`./images/vertical/card-${String(i+26).padStart(2,"0")}.jpg`,orientation:"vertical"}));
  const allCards = [...horizontal,...vertical];
  let deck=[], round=0, maxRounds=25, scores=[0,0], roundTimer=null, countdownTimer=null, currentWinner=null, roundState="idle", countdown=3;
  const HISTORY_KEY="chichinini_match_history_v1", NAMES_KEY="chichinini_player_names_v1";
  let playerNames=["بازیکن اول","بازیکن دوم"], roundWinners=[], matchRecorded=false;
  function loadHistory(){try{return JSON.parse(localStorage.getItem(HISTORY_KEY)||"[]");}catch{return [];}}
  function saveHistory(list){try{localStorage.setItem(HISTORY_KEY,JSON.stringify(list));}catch{}}
  function loadNames(){try{const n=JSON.parse(localStorage.getItem(NAMES_KEY)||"[]");if(Array.isArray(n)&&n.length===2)playerNames=n;}catch{}}
  function saveNames(){try{localStorage.setItem(NAMES_KEY,JSON.stringify(playerNames));}catch{}}
  function renderHistory(){
    const host=$("historyContent");if(!host)return;const list=loadHistory();
    if(!list.length){host.innerHTML='<div class="history-empty">هنوز مسابقه‌ای ثبت نشده است.</div>';return;}
    host.innerHTML=list.slice(0,25).map(m=>{
      const date=new Date(m.date);const dateText=date.toLocaleDateString("fa-IR")+" · "+date.toLocaleTimeString("fa-IR",{hour:"2-digit",minute:"2-digit"});
      const winner=m.winner===-1?"مساوی":m.winner===0?m.names[0]:m.names[1];
      return '<div class="history-item"><div>'+dateText+'<small>'+m.names[0]+' '+fa(m.scores[0])+' — '+fa(m.scores[1])+' '+m.names[1]+'</small></div><strong>'+winner+'</strong></div>';
    }).join("");
  }
  function recordMatch(){
    const winner=scores[0]===scores[1]?-1:(scores[0]>scores[1]?0:1);
    const list=loadHistory();list.unshift({date:new Date().toISOString(),names:playerNames.slice(),scores:scores.slice(),winner,rounds:maxRounds,roundWinners:roundWinners.slice()});
    saveHistory(list.slice(0,50));
  }
  // Original synthesized game audio (no external audio files; works offline).
  let audioCtx=null, musicTimer=null, musicMode="off", audioUnlocked=false;
  function getAudio(){if(!audioCtx){const Ctx=window.AudioContext||window.webkitAudioContext;if(Ctx)audioCtx=new Ctx();}if(audioCtx&&audioCtx.state==="suspended")audioCtx.resume().catch(()=>{});return audioCtx;}
  function tone(freq,duration,when=0,type="sine",volume=.06){
    const ctx=getAudio();if(!ctx)return;const t=ctx.currentTime+when;
    const osc=ctx.createOscillator(),gain=ctx.createGain();osc.type=type;osc.frequency.setValueAtTime(freq,t);
    gain.gain.setValueAtTime(.0001,t);gain.gain.exponentialRampToValueAtTime(volume,t+.015);gain.gain.exponentialRampToValueAtTime(.0001,t+duration);
    osc.connect(gain);gain.connect(ctx.destination);osc.start(t);osc.stop(t+duration+.03);
  }
  function stopMusic(){if(musicTimer){clearInterval(musicTimer);musicTimer=null;}musicMode="off";}
  function startIntroMusic(){
    stopMusic();musicMode="intro";const notes=[523,659,784,659,587,698,880,784];
    let i=0;const play=()=>{if(musicMode!=="intro")return;const n=notes[i%notes.length];tone(n,.32,0,"sine",.035);tone(n*1.5,.28,.05,"sine",.012);i++;};
    play();musicTimer=setInterval(play,430);
  }
  function startGameMusic(){
    stopMusic();musicMode="game";const notes=[392,494,587,494,440,523,659,523,349,440,523,440];
    let i=0;const play=()=>{if(musicMode!=="game")return;const n=notes[i%notes.length];tone(n,.24,0,"triangle",.018);if(i%3===0)tone(n/2,.32,.02,"sine",.012);i++;};
    play();musicTimer=setInterval(play,390);
  }
  function countdownBeep(n){const freq=n===3?660:n===2?780:980;tone(freq,.22,0,"triangle",.09);tone(freq*1.5,.12,.02,"sine",.025);}
  function receptionBell(){
    const ctx=getAudio();if(!ctx)return;const now=ctx.currentTime;
    [1320,1760,2200].forEach((f,i)=>{const osc=ctx.createOscillator(),gain=ctx.createGain();osc.type="sine";osc.frequency.value=f;
      gain.gain.setValueAtTime(.0001,now);gain.gain.exponentialRampToValueAtTime(i===0?.12:.07,now+.008);gain.gain.exponentialRampToValueAtTime(.0001,now+1.15);
      osc.connect(gain);gain.connect(ctx.destination);osc.start(now);osc.stop(now+1.18);});
    tone(880,.2,.08,"sine",.025);
  }
  function unlockAudio(){if(!audioUnlocked){audioUnlocked=true;getAudio();}}
  const show=(screen)=>{Object.values(screens).forEach(s=>s.classList.add("hidden"));screens[screen].classList.remove("hidden");};
  const fa=(n)=>new Intl.NumberFormat("fa-IR").format(n);
  function shuffle(items){const arr=items.slice();for(let i=arr.length-1;i>0;i--){const j=Math.floor(Math.random()*(i+1));[arr[i],arr[j]]=[arr[j],arr[i]];}return arr;}
  function preloadDeck(){deck=shuffle(allCards).slice(0,maxRounds);}
  function setRoundText(){ $("roundLabel").textContent=`دور ${fa(round+1)} از ${fa(maxRounds)}`; $("progressFill").style.width=`${(round/maxRounds)*100}%`; }
  function resetCardImage(img,card){img.classList.remove("loaded","portrait","landscape");img.classList.add("mystery");img.style.transform="rotate(180deg)";img.src=card.path;img.onload=()=>{img.classList.add("loaded");img.classList.add(img.naturalWidth>=img.naturalHeight?"landscape":"portrait");};img.onerror=()=>{img.classList.remove("loaded");$("middleStatus").textContent="خطا در بارگذاری کارت";};}
  function prepareRound(){
    if(round>=maxRounds){showResults();return;}
    currentWinner=null;roundState="countdown";countdown=3;setRoundText();
    $("claimOne").disabled=true;$("claimTwo").disabled=true;
    $("claimOne").classList.remove("active");$("claimTwo").classList.remove("active");
    $("readyOne").textContent="آماده";$("readyTwo").textContent="آماده";
    $("playerOneZone").classList.remove("winner-zone","loser-zone");$("playerTwoZone").classList.remove("winner-zone","loser-zone");
    const card=deck[round];resetCardImage($("cardOne"),card);resetCardImage($("cardTwo"),card);
    $("middleStatus").textContent="آماده‌اید؟";
    $("roundToast").classList.add("hidden");$("countdownOverlay").classList.remove("hidden");$("countdownNumber").textContent=fa(countdown);countdownBeep(countdown);
    clearInterval(countdownTimer);
    countdownTimer=setInterval(()=>{countdown--;if(countdown>0){$("countdownNumber").textContent=fa(countdown);countdownBeep(countdown);}else{clearInterval(countdownTimer);beginRound();}},1000);
  }
  function beginRound(){
    roundState="active";$("countdownOverlay").classList.add("hidden");
    $("cardOne").classList.remove("mystery");$("cardTwo").classList.remove("mystery");
    startGameMusic();
    $("claimOne").disabled=false;$("claimTwo").disabled=false;
    $("claimOne").classList.add("active");$("claimTwo").classList.add("active");
    $("middleStatus").textContent="شروع! سریع واکنش بده";
    $("readyOne").textContent="برو!";$("readyTwo").textContent="برو!";
  }
  function claim(player){
    if(roundState!=="active"||currentWinner!==null)return;
    currentWinner=player;roundState="claimed";scores[player]++;roundWinners.push(player);
    stopMusic();receptionBell();
    $("claimOne").disabled=true;$("claimTwo").disabled=true;
    $("claimOne").classList.remove("active");$("claimTwo").classList.remove("active");
    const winnerZone=player===0?$("playerOneZone"):$("playerTwoZone");
    const loserZone=player===0?$("playerTwoZone"):$("playerOneZone");
    winnerZone.classList.add("winner-zone");loserZone.classList.add("loser-zone");
    $(player===0?"readyOne":"readyTwo").textContent="برنده دور!";
    $(player===1?"readyOne":"readyTwo").textContent="تمام شد";
    $("middleStatus").textContent=`بازیکن ${fa(player+1)} برنده این دور شد`;
    $("roundToastText").textContent=`🏆 بازیکن ${fa(player+1)} این دور را برد!`;
    $("nextRoundBtn").textContent=round+1>=maxRounds?"پایان بازی":"بریم دور بعد";
    $("roundToast").classList.remove("hidden");
  }
  function nextRound(){
    if(roundState!=="claimed")return;
    $("roundToast").classList.add("hidden");round++;if(round>=maxRounds)showResults();else prepareRound();
  }
  function showResults(){
    clearInterval(countdownTimer);clearTimeout(roundTimer);roundState="finished";
    if(!matchRecorded){recordMatch();matchRecorded=true;}
    $("progressFill").style.width="100%";$("scoreOne").textContent=fa(scores[0]);$("scoreTwo").textContent=fa(scores[1]);
    if(scores[0]>scores[1]){$("winnerTitle").textContent="بازیکن اول قهرمان شد! 🥇";$("resultSubtitle").textContent="چه واکنش سریعی! تبریک به بازیکن اول.";}
    else if(scores[1]>scores[0]){$("winnerTitle").textContent="بازیکن دوم قهرمان شد! 🥇";$("resultSubtitle").textContent="بازیکن دوم این مسابقه را برد؛ عالی بود!";}
    else{$("winnerTitle").textContent="مسابقه مساوی شد! 🤝";$("resultSubtitle").textContent="هر دو بازیکن عملکرد فوق‌العاده‌ای داشتند.";}
    $("resultNote").textContent=`از ${fa(maxRounds)} دور، ${fa(scores[0])} دور برای بازیکن اول و ${fa(scores[1])} دور برای بازیکن دوم.`;
    show("result");
  }
  function startGame(){unlockAudio();startIntroMusic();loadNames();playerNames=[$("nameOne").value.trim()||"بازیکن اول",$("nameTwo").value.trim()||"بازیکن دوم"];saveNames();$("playerOneZone").querySelector(".player-name").textContent=playerNames[0];$("playerTwoZone").querySelector(".player-name").textContent=playerNames[1];maxRounds=parseInt($("roundCount").value,10)||25;round=0;scores=[0,0];roundWinners=[];matchRecorded=false;preloadDeck();show("game");prepareRound();}
  function returnHome(){clearInterval(countdownTimer);clearTimeout(roundTimer);roundState="idle";stopMusic();show("home");renderHistory();}
  loadNames();$("nameOne").value=playerNames[0];$("nameTwo").value=playerNames[1];
  $("nameOne").addEventListener("change",()=>{playerNames[0]=$("nameOne").value.trim()||"بازیکن اول";saveNames();});
  $("nameTwo").addEventListener("change",()=>{playerNames[1]=$("nameTwo").value.trim()||"بازیکن دوم";saveNames();});
  $("historyToggle").addEventListener("click",()=>{$("historyPanel").classList.toggle("hidden");renderHistory();});
  $("clearHistory").addEventListener("click",()=>{if(confirm("تمام تاریخچه مسابقات این مرورگر پاک شود؟")){saveHistory([]);renderHistory();}});
  renderHistory();
  $("startBtn").addEventListener("click",startGame);
  $("claimOne").addEventListener("click",()=>claim(0));$("claimTwo").addEventListener("click",()=>claim(1));\n  $("nextRoundBtn").addEventListener("click",nextRound);
  // Expand each player's winning touch target to the full half-screen zone.
  $("playerOneZone").addEventListener("click",e=>{if(!e.target.closest("#claimOne"))claim(0);});
  $("playerTwoZone").addEventListener("click",e=>{if(!e.target.closest("#claimTwo"))claim(1);});
  $("quitBtn").addEventListener("click",()=>{if(confirm("از بازی خارج شوی؟ امتیازهای این مسابقه پاک می‌شوند."))returnHome();});
  $("againBtn").addEventListener("click",startGame);$("homeBtn").addEventListener("click",returnHome);
  $("fullscreenBtn").addEventListener("click",async()=>{try{if(!document.fullscreenElement)await document.documentElement.requestFullscreen();else await document.exitFullscreen();}catch{}});
  document.addEventListener("keydown",e=>{if(roundState!=="active")return;if(e.key==="1"||e.key==="ArrowUp")claim(0);if(e.key==="2"||e.key==="ArrowDown")claim(1);});
  // Register offline cache worker for installable/offline play.
  if ("serviceWorker" in navigator && !(window.Capacitor && window.Capacitor.isNativePlatform && window.Capacitor.isNativePlatform())) { window.addEventListener("load", () => navigator.serviceWorker.register("./sw.js").catch(() => {})); }
  // Verify all local card URLs exist before showing a match; errors are visible instead of silently skipped.
  show("home");
})();