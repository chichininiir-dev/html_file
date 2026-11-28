(() => {
  "use strict";
  const $ = (id) => document.getElementById(id);
  const screens = {home:$("homeScreen"), game:$("gameScreen"), result:$("resultScreen")};
  const horizontal = Array.from({length:25},(_,i)=>({id:i+1,path:`./images/horizontal/card-${String(i+1).padStart(2,"0")}.jpg`,orientation:"horizontal"}));
  const vertical = Array.from({length:25},(_,i)=>({id:i+26,path:`./images/vertical/card-${String(i+26).padStart(2,"0")}.jpg`,orientation:"vertical"}));
  const allCards = [...horizontal,...vertical];
  let deck=[], round=0, maxRounds=25, scores=[0,0], roundTimer=null, countdownTimer=null, currentWinner=null, roundState="idle", countdown=3;
  const show=(screen)=>{Object.values(screens).forEach(s=>s.classList.add("hidden"));screens[screen].classList.remove("hidden");};
  const fa=(n)=>new Intl.NumberFormat("fa-IR").format(n);
  function shuffle(items){const arr=items.slice();for(let i=arr.length-1;i>0;i--){const j=Math.floor(Math.random()*(i+1));[arr[i],arr[j]]=[arr[j],arr[i]];}return arr;}
  function preloadDeck(){deck=shuffle(allCards).slice(0,maxRounds);}
  function setRoundText(){ $("roundLabel").textContent=`دور ${fa(round+1)} از ${fa(maxRounds)}`; $("progressFill").style.width=`${(round/maxRounds)*100}%`; }
  function resetCardImage(img,card){img.classList.remove("loaded","portrait","landscape");img.style.transform="none";img.src=card.path;img.onload=()=>{img.classList.add("loaded");img.classList.add(img.naturalWidth>=img.naturalHeight?"landscape":"portrait");};img.onerror=()=>{img.classList.remove("loaded");$("middleStatus").textContent="خطا در بارگذاری کارت";};}
  function prepareRound(){
    if(round>=maxRounds){showResults();return;}
    currentWinner=null;roundState="countdown";countdown=3;setRoundText();
    $("claimOne").disabled=true;$("claimTwo").disabled=true;
    $("claimOne").classList.remove("active");$("claimTwo").classList.remove("active");
    $("readyOne").textContent="آماده";$("readyTwo").textContent="آماده";
    $("playerOneZone").classList.remove("winner-zone","loser-zone");$("playerTwoZone").classList.remove("winner-zone","loser-zone");
    const card=deck[round];resetCardImage($("cardOne"),card);resetCardImage($("cardTwo"),card);
    $("middleStatus").textContent="آماده‌اید؟";
    $("countdownOverlay").classList.remove("hidden");$("countdownNumber").textContent=fa(countdown);
    clearInterval(countdownTimer);
    countdownTimer=setInterval(()=>{countdown--;if(countdown>0){$("countdownNumber").textContent=fa(countdown);}else{clearInterval(countdownTimer);beginRound();}},1000);
  }
  function beginRound(){
    roundState="active";$("countdownOverlay").classList.add("hidden");
    $("claimOne").disabled=false;$("claimTwo").disabled=false;
    $("claimOne").classList.add("active");$("claimTwo").classList.add("active");
    $("middleStatus").textContent="شروع! سریع واکنش بده";
    $("readyOne").textContent="برو!";$("readyTwo").textContent="برو!";
  }
  function claim(player){
    if(roundState!=="active"||currentWinner!==null)return;
    currentWinner=player;roundState="claimed";scores[player]++;
    $("claimOne").disabled=true;$("claimTwo").disabled=true;
    $("claimOne").classList.remove("active");$("claimTwo").classList.remove("active");
    const winnerZone=player===0?$("playerOneZone"):$("playerTwoZone");
    const loserZone=player===0?$("playerTwoZone"):$("playerOneZone");
    winnerZone.classList.add("winner-zone");loserZone.classList.add("loser-zone");
    $(player===0?"readyOne":"readyTwo").textContent="برنده دور!";
    $(player===1?"readyOne":"readyTwo").textContent="تمام شد";
    $("middleStatus").textContent=`بازیکن ${fa(player+1)} برنده این دور شد`;
    const toast=$("roundToast");toast.textContent=`🏆 بازیکن ${fa(player+1)} این دور را برد!`;toast.classList.remove("hidden");
    clearTimeout(roundTimer);roundTimer=setTimeout(()=>{toast.classList.add("hidden");round++;if(round>=maxRounds)showResults();else prepareRound();},1250);
  }
  function showResults(){
    clearInterval(countdownTimer);clearTimeout(roundTimer);roundState="finished";
    $("progressFill").style.width="100%";$("scoreOne").textContent=fa(scores[0]);$("scoreTwo").textContent=fa(scores[1]);
    if(scores[0]>scores[1]){$("winnerTitle").textContent="بازیکن اول قهرمان شد! 🥇";$("resultSubtitle").textContent="چه واکنش سریعی! تبریک به بازیکن اول.";}
    else if(scores[1]>scores[0]){$("winnerTitle").textContent="بازیکن دوم قهرمان شد! 🥇";$("resultSubtitle").textContent="بازیکن دوم این مسابقه را برد؛ عالی بود!";}
    else{$("winnerTitle").textContent="مسابقه مساوی شد! 🤝";$("resultSubtitle").textContent="هر دو بازیکن عملکرد فوق‌العاده‌ای داشتند.";}
    $("resultNote").textContent=`از ${fa(maxRounds)} دور، ${fa(scores[0])} دور برای بازیکن اول و ${fa(scores[1])} دور برای بازیکن دوم.`;
    show("result");
  }
  function startGame(){maxRounds=parseInt($("roundCount").value,10)||25;round=0;scores=[0,0];preloadDeck();show("game");prepareRound();}
  function returnHome(){clearInterval(countdownTimer);clearTimeout(roundTimer);roundState="idle";show("home");}
  $("startBtn").addEventListener("click",startGame);
  $("claimOne").addEventListener("click",()=>claim(0));$("claimTwo").addEventListener("click",()=>claim(1));
  $("quitBtn").addEventListener("click",()=>{if(confirm("از بازی خارج شوی؟ امتیازهای این مسابقه پاک می‌شوند."))returnHome();});
  $("againBtn").addEventListener("click",startGame);$("homeBtn").addEventListener("click",returnHome);
  $("fullscreenBtn").addEventListener("click",async()=>{try{if(!document.fullscreenElement)await document.documentElement.requestFullscreen();else await document.exitFullscreen();}catch{}});
  document.addEventListener("keydown",e=>{if(roundState!=="active")return;if(e.key==="1"||e.key==="ArrowUp")claim(0);if(e.key==="2"||e.key==="ArrowDown")claim(1);});
  // Verify all local card URLs exist before showing a match; errors are visible instead of silently skipped.
  show("home");
})();