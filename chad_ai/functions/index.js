const {onRequest}=require('firebase-functions/v2/https');
const {defineSecret}=require('firebase-functions/params');
const admin=require('firebase-admin');
admin.initializeApp();
const GEMINI_KEY=defineSecret('GEMINI_API_KEY');
const gk=()=>String(GEMINI_KEY.value()||'').replace(/[^\x21-\x7E]/g,'');
// Unlimited for everyone for now (paid feature later). Usage is still counted per user per day
// in Firestore aiUsage/{uid}_{date}, so a paid tier can be enforced later by lowering this for free users.
// 500 is only a runaway-cost guard, far above normal use.
const DAILY_LIMIT=500;
// Tried in order; falls through if a model is unavailable or rejects audio.
const MODELS=['gemini-3.5-flash-lite','gemini-3.8-flash','gemini-2.5-flash'];
const MIME={m4a:'audio/aac',mp4:'audio/aac',aac:'audio/aac',mp3:'audio/mp3',wav:'audio/wav',ogg:'audio/ogg',opus:'audio/ogg',flac:'audio/flac'};
const PROMPT='You are processing a phone call recording for a personal contacts app. The call may be in Hindi, English or a mix; TRANSCRIBE, DO NOT TRANSLATE: write what was actually said, word for word, in Hinglish, meaning Hindi written in English/Roman letters the way people text (e.g. Kal shaam tak payment bhej dunga). Never translate Hindi into English; Hindi words stay Hindi and English words stay English, exactly as the speakers said them. Keep names, numbers and dates as spoken. Never use Devanagari script. The summary field must be in the same Hinglish style. Return JSON with: "short": 2-3 sentence summary of what the call was about, including any promises, dates, amounts or follow-ups; "transcript": the conversation in order as an array of {"speaker":"ME" or "OTHER","text":"..."} turns, where ME is the owner of the phone (the user of this app) and OTHER is the person they are talking to. Work out who is who from the names, greetings and context (e.g. who is addressed by which name, who is calling for what); if truly unsure, treat the first speaker as ME. If more than two people speak (someone joins, speakerphone, conference), give each extra voice its own speaker code P3, P4, ... and add a "who" field with the name only if it is said in the call (otherwise omit it). In the summary use the real names when known instead of saying person A or B. Keep turns natural and complete but trim filler. If the audio is silent or unintelligible, return a short saying so and an empty transcript.';

const LANGN={en:'English',hi:'Hindi',or:'Odia',bn:'Bengali',mr:'Marathi',gu:'Gujarati',pa:'Punjabi',ta:'Tamil',te:'Telugu',kn:'Kannada',ml:'Malayalam'};
function langNote(tr,sum){
  let t='';
  if(tr==='hing')t+=' LANGUAGE OVERRIDE for the transcript: Hinglish only (Hindi in Roman letters, as people text), exactly as spoken.';
  if(sum==='hing')t+=' LANGUAGE OVERRIDE for the "short" summary: Hinglish (Hindi in Roman letters).';
  if(LANGN[tr]){t+=tr==='en'
    ?' LANGUAGE OVERRIDE for the transcript: write every transcript turn in natural English, translating whatever was spoken into English (ignore the earlier rule about not translating and about Hinglish).'
    :' LANGUAGE OVERRIDE for the transcript: write every transcript turn in '+LANGN[tr]+' using its native script, exactly as spoken (ignore the earlier rule about Hinglish and never using Devanagari; English words may stay in Roman letters).';}
  if(LANGN[sum]){t+=' LANGUAGE OVERRIDE for the "short" summary: write it in '+LANGN[sum]+(sum==='en'?'':' using its native script')+'.';}
  return t;
}
exports.summarizeCall=onRequest({secrets:[GEMINI_KEY],cors:true,timeoutSeconds:120,memory:'512MiB',maxInstances:5},async(req,res)=>{
  try{
    if(req.method!=='POST')return res.status(405).json({error:'POST only'});
    const h=req.headers.authorization||'';
    const tok=h.startsWith('Bearer ')?h.slice(7):'';
    if(!tok)return res.status(401).json({error:'Not signed in'});
    let uid;try{uid=(await admin.auth().verifyIdToken(tok)).uid;}catch(e){return res.status(401).json({error:'Sign-in expired'});}
    const {audio,mime,name,question,calls,meName,otherName,trLang,sumLang}=req.body||{};
    // Translate existing summaries into another language (text only, no audio)
    if(Array.isArray(req.body&&req.body.translate)){
      const items=req.body.translate.slice(0,25).map(t=>({id:String(t&&t.id),text:String((t&&t.text)||'').slice(0,1500)})).filter(t=>t.text);
      const tl=String(req.body.to||'');
      const target=tl==='hing'?'Hinglish (Hindi written in English/Roman letters, as people text)':(LANGN[tl]?LANGN[tl]+(tl==='en'?'':' using its native script'):'');
      if(!target||!items.length)return res.status(400).json({error:'Nothing to translate'});
      const TRP='Translate each call summary below into '+target+'. Keep every name, number, date and amount exactly as it is. Keep the same meaning and about the same length; do not add or remove anything. Return JSON: an array of objects {id,text} using the same ids.\n'+JSON.stringify(items);
      let out=null,lastErr='';
      for(const m of MODELS){
        const r=await fetch('https://generativelanguage.googleapis.com/v1beta/models/'+m+':generateContent',{method:'POST',headers:{'Content-Type':'application/json','x-goog-api-key':gk()},body:JSON.stringify({contents:[{parts:[{text:TRP}]}],generationConfig:{responseMimeType:'application/json',responseSchema:{type:'ARRAY',items:{type:'OBJECT',properties:{id:{type:'STRING'},text:{type:'STRING'}},required:['id','text']}}}})});
        const jj=await r.json();
        if(r.ok){out=(((jj.candidates||[])[0]||{}).content||{}).parts;break;}
        lastErr=(jj.error&&jj.error.message)||String(r.status);
        if(r.status===429||r.status===401||r.status===403)break;
      }
      if(!out)return res.status(502).json({error:'AI error: '+lastErr});
      let arr;try{arr=JSON.parse(out.map(p=>p.text||'').join(''));}catch(e){return res.status(502).json({error:'AI returned an unreadable answer'});}
      const ids=new Set(items.map(t=>t.id));
      return res.json({items:(Array.isArray(arr)?arr:[]).filter(t=>t&&ids.has(String(t.id))&&String(t.text||'').trim()).map(t=>({id:String(t.id),text:String(t.text).slice(0,2000)}))});
    }
    if(question&&Array.isArray(calls)){
      const q=String(question).slice(0,500);
      const list=calls.slice(0,250).map(c=>({id:String(c.id),who:String(c.name||'').slice(0,60),when:String(c.date||'').slice(0,40),summary:String(c.short||'').slice(0,600),talk:String(c.talk||'').slice(0,3000)}));
      const ASK='You search a user\'s own past phone calls. Given their question and a list of calls (each has id, who, when, summary, talk), The user may write in English, Hindi or Hinglish (Hindi in Roman letters) and calls may be in any of these; match by meaning across languages (e.g. paisa and rupay mean money, kal means tomorrow or yesterday) and write the answer in the same language style as the question. Find ALL the calls that answer or relate to it. Return JSON: {"answer": a direct 1-3 sentence answer to the question using only the calls (mention who and when; if nothing matches say so), "matches": EVERY call that is relevant (up to 15, never stop at just the best one; include all calls that mention the same amount, person, topic or place) {"id": call id, "why": short reason, "quote": the most relevant 1-2 lines copied from that call\'s talk or summary}} ordered best first. Use only ids from the list.\nQuestion: '+q+'\nCalls: '+JSON.stringify(list);
      let out=null,lastErr='';
      for(const m of MODELS){
        const r=await fetch('https://generativelanguage.googleapis.com/v1beta/models/'+m+':generateContent',{method:'POST',headers:{'Content-Type':'application/json','x-goog-api-key':gk()},body:JSON.stringify({contents:[{parts:[{text:ASK}]}],generationConfig:{responseMimeType:'application/json'}})});
        const jj=await r.json();
        if(r.ok){out=(((jj.candidates||[])[0]||{}).content||{}).parts;break;}
        lastErr=(jj.error&&jj.error.message)||String(r.status);
        if(r.status===429||r.status===401||r.status===403)break;
      }
      if(!out)return res.status(502).json({error:'AI error: '+lastErr});
      let parsed;try{parsed=JSON.parse(out.map(p=>p.text||'').join(''));}catch(e){return res.status(502).json({error:'AI returned an unreadable answer'});}
      const ids=new Set(list.map(c=>c.id));
      return res.json({answer:String(parsed.answer||''),matches:(Array.isArray(parsed.matches)?parsed.matches:[]).filter(m=>ids.has(String(m.id))).slice(0,15).map(m=>({id:String(m.id),why:String(m.why||''),quote:String(m.quote||'')}))});
    }
    if(!audio)return res.status(400).json({error:'No audio'});
    if(audio.length>26*1024*1024)return res.status(413).json({error:'Recording too large'});
    // daily limit
    const day=new Date().toISOString().slice(0,10);
    const ref=admin.firestore().doc('aiUsage/'+uid+'_'+day+'_v2');
    const cur=await ref.get();
    if((cur.exists?cur.data().n:0)>=DAILY_LIMIT)return res.status(429).json({error:'Daily AI summary limit reached ('+DAILY_LIMIT+'). Try tomorrow.'});
    const ext=((name||'').split('.').pop()||'').toLowerCase();
    const mt=MIME[ext]||(mime&&mime.startsWith('audio/')?mime:'audio/mp3');
    const body=JSON.stringify({contents:[{parts:[{text:PROMPT+langNote(String(trLang||''),String(sumLang||''))+(meName||otherName?' Known names: the phone owner (ME) is "'+String(meName||'unknown').slice(0,60)+'"; the other person (OTHER) is saved in their contacts as "'+String(otherName||'unknown').slice(0,60)+'" (the saved label may include a note or place, so use just the person\'s name).':'')},{inline_data:{mime_type:mt,data:audio}}]}],generationConfig:{responseMimeType:'application/json',responseSchema:{type:'OBJECT',properties:{short:{type:'STRING'},transcript:{type:'ARRAY',items:{type:'OBJECT',properties:{speaker:{type:'STRING'},who:{type:'STRING'},text:{type:'STRING'}},required:['speaker','text']}}},required:['short','transcript']}}});
    let j=null,lastErr='';
    for(const m of MODELS){
      const r=await fetch('https://generativelanguage.googleapis.com/v1beta/models/'+m+':generateContent',{method:'POST',headers:{'Content-Type':'application/json','x-goog-api-key':gk()},body});
      const jj=await r.json();
      if(r.ok){j=jj;break;}
      lastErr=(jj.error&&jj.error.message)||String(r.status);
      if(r.status===429||r.status===401||r.status===403)break;   // quota/key problem: other models won't help
    }
    if(!j)return res.status(502).json({error:'AI error: '+lastErr});
    const text=(((j.candidates||[])[0]||{}).content||{}).parts;
    const out=(text||[]).map(p=>p.text||'').join('').trim();
    if(!out)return res.status(502).json({error:'AI returned no summary'});
    let parsed;try{parsed=JSON.parse(out);}catch(e){parsed={short:out,transcript:[]};}
    await ref.set({n:admin.firestore.FieldValue.increment(1),uid,day},{merge:true});
    res.json({short:String(parsed.short||''),transcript:Array.isArray(parsed.transcript)?parsed.transcript.slice(0,400):[]});
  }catch(e){res.status(500).json({error:'Server error'});}
});

// ================= Share CHAD to CHAD =================
// Contacts are sent by Gmail address (inbox) or by link. Access to Firestore is only through these functions.
const crypto=require('crypto');
const SHARE_FIELDS=['name','numbers','e1','e2','work','rel','tags','web','socials','fBd','fHouseNo','fAddr1','fCity','fState','fPin','fCountry'];
const SHARE_TTL=30*86400000, LINK_TTL=7*86400000, SHARE_DAY=100, LINK_DAY=30, MAX_PER_SEND=30;
const EMAIL_RE=/^[^\s@]+@[^\s@]+\.[^\s@]+$/;
function normEmail(e){
  e=String(e||'').trim().toLowerCase();if(!EMAIL_RE.test(e)||e.length>120)return '';
  let [l,d]=e.split('@');
  if(d==='googlemail.com')d='gmail.com';
  if(d==='gmail.com'){l=l.split('+')[0].replace(/\./g,'');}
  return l+'@'+d;
}
const ekey=e=>crypto.createHash('sha256').update(e).digest('hex').slice(0,40);
function cleanContact(c){
  if(!c||typeof c!=='object')return null;
  const o={};
  for(const k of SHARE_FIELDS){
    let v=c[k];if(v==null||v==='')continue;
    if(k==='numbers'){if(!Array.isArray(v))continue;v=v.slice(0,12).map(n=>({val:String((n&&n.val)||n||'').slice(0,30),label:String((n&&n.label)||'').slice(0,20)})).filter(n=>n.val);if(!v.length)continue;}
    else if(k==='tags'){if(!Array.isArray(v))continue;v=v.slice(0,20).map(t=>String(t).slice(0,30));}
    else if(k==='socials'){if(!Array.isArray(v))continue;v=v.slice(0,10).map(s=>({type:String((s&&s.type)||'').slice(0,20),val:String((s&&(s.val||s.url||s.handle))||'').slice(0,120)})).filter(s=>s.val);if(!v.length)continue;}
    else v=String(v).slice(0,200);
    o[k]=v;
  }
  if(!o.name||!String(o.name).trim())return null;
  return o;
}
async function shareAuth(req){
  const h=req.headers.authorization||'';const tok=h.startsWith('Bearer ')?h.slice(7):'';
  if(!tok)return null;
  try{const d=await admin.auth().verifyIdToken(tok);const email=normEmail(d.email||'');if(!email)return null;return {uid:d.uid,email,rawEmail:String(d.email||'').toLowerCase()};}catch(e){return null;}
}
async function bumpDay(db,uid,kind,limit,by){
  const day=new Date().toISOString().slice(0,10),ref=db.collection('shareUsage').doc(uid+'_'+kind+'_'+day);
  const s=await ref.get(),n=(s.exists&&s.data().n)||0;
  if(n+by>limit)return false;
  await ref.set({n:n+by,uid,kind,day},{merge:true});return true;
}
exports.chadShare=onRequest({cors:true,timeoutSeconds:30,memory:'256MiB',maxInstances:5},async(req,res)=>{
  try{
    if(req.method!=='POST')return res.status(405).json({error:'POST only'});
    const me=await shareAuth(req);if(!me)return res.status(401).json({error:'Not signed in'});
    const db=admin.firestore();const b=req.body||{};const a=String(b.a||'');
    const myKey=ekey(me.email);
    if(a==='send'){
      const to=normEmail(b.to);if(!to)return res.status(400).json({error:'That Gmail address does not look right.'});
      if(to===me.email)return res.status(400).json({error:'That is your own Gmail.'});
      const list=(Array.isArray(b.contacts)?b.contacts:[]).slice(0,MAX_PER_SEND).map(cleanContact).filter(Boolean);
      if(!list.length)return res.status(400).json({error:'Nothing to send.'});
      if(!(await bumpDay(db,me.uid,'send',SHARE_DAY,list.length)))return res.status(429).json({error:'Daily sharing limit reached. Try again tomorrow.'});
      const toKey=ekey(to);
      const blocked=(await db.collection('shareBlocks').doc(toKey+'_'+myKey).get()).exists;
      if(!blocked){
        const batch=db.batch(),fromName=String(b.fromName||'').slice(0,60),now=Date.now();
        list.forEach(c=>{batch.set(db.collection('shares').doc(),{toKey,fromKey:myKey,from:me.rawEmail,fromName,contact:c,ts:now,status:'pending'});});
        await batch.commit();
      }
      return res.json({ok:true,sent:list.length});
    }
    if(a==='inbox'){
      const snap=await db.collection('shares').where('toKey','==',myKey).where('status','==','pending').limit(200).get();
      const now=Date.now(),items=[],dead=[];
      snap.forEach(d=>{const x=d.data();if(now-x.ts>SHARE_TTL){dead.push(d.ref);return;}items.push({id:d.id,fromName:x.fromName||'',ts:x.ts,contact:x.contact});});
      dead.forEach(r=>r.delete().catch(()=>{}));
      items.sort((p,q)=>q.ts-p.ts);
      return res.json({items});
    }
    if(a==='resolve'){
      const id=String(b.id||''),r=String(b.r||'');
      if(!id||!['save','delete','block'].includes(r))return res.status(400).json({error:'Bad request'});
      const ref=db.collection('shares').doc(id),s=await ref.get();
      if(!s.exists||s.data().toKey!==myKey)return res.json({ok:true});
      const x=s.data();
      if(r==='block'){
        await db.collection('shareBlocks').doc(myKey+'_'+x.fromKey).set({ts:Date.now()});
        const all=await db.collection('shares').where('toKey','==',myKey).where('fromKey','==',x.fromKey).get();
        const batch=db.batch();all.forEach(d=>batch.delete(d.ref));await batch.commit();
      }else await ref.delete();
      return res.json({ok:true});
    }
    if(a==='link'){
      const list=(Array.isArray(b.contacts)?b.contacts:[]).slice(0,MAX_PER_SEND).map(cleanContact).filter(Boolean);
      if(!list.length)return res.status(400).json({error:'Nothing to share.'});
      if(!(await bumpDay(db,me.uid,'link',LINK_DAY,1)))return res.status(429).json({error:'Daily link limit reached. Try again tomorrow.'});
      const id=crypto.randomBytes(16).toString('hex'),exp=Date.now()+LINK_TTL;
      await db.collection('shareLinks').doc(id).set({contacts:list,from:me.rawEmail,fromName:String(b.fromName||'').slice(0,60),ts:Date.now(),exp});
      return res.json({ok:true,id,exp});
    }
    return res.status(400).json({error:'Unknown action'});
  }catch(e){return res.status(500).json({error:'Server error'});}
});
// Public (no sign-in): opens a shared link. The id is a random 128-bit secret.
exports.chadLink=onRequest({cors:true,timeoutSeconds:15,memory:'256MiB',maxInstances:5},async(req,res)=>{
  try{
    const id=String((req.query&&req.query.id)||(req.body&&req.body.id)||'').toLowerCase();
    if(!/^[0-9a-f]{32}$/.test(id))return res.status(404).json({error:'This link is not valid.'});
    const s=await admin.firestore().collection('shareLinks').doc(id).get();
    if(!s.exists)return res.status(404).json({error:'This link is not valid.'});
    const x=s.data();
    if(Date.now()>x.exp)return res.status(410).json({error:'This link has expired. Ask the sender for a new one.'});
    return res.json({contacts:x.contacts,fromName:x.fromName||'',exp:x.exp});
  }catch(e){return res.status(500).json({error:'Server error'});}
});
