package com.multi0819.nearvoice
import android.app.*
import android.content.*
import android.media.*
import android.net.Uri
import android.os.*
import android.speech.tts.*
import java.util.Locale
import org.json.JSONObject
@android.annotation.SuppressLint("MissingPermission")
class PlaybackService:Service(){
 private val handler=Handler(Looper.getMainLooper());private val queue=EventQueue();private val events=mutableMapOf<String,Triple<Reservation,String,String>>()
 private var current:String?=null;private var tts:TextToSpeech?=null;private var initialized=false;private var ttsOk=false
 private var sound:Ringtone?=null;private var focus:AudioFocusRequest?=null;private var lock:PowerManager.WakeLock?=null
 private val finishTimeout=Runnable{finishCurrent()}
 companion object {
  private fun mediaAttributes()=AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
  private fun isBluetoothMedia(type:Int):Boolean =
   type==AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
   (Build.VERSION.SDK_INT>=28&&type==AudioDeviceInfo.TYPE_HEARING_AID) ||
   (Build.VERSION.SDK_INT>=31&&(type==AudioDeviceInfo.TYPE_BLE_HEADSET||type==AudioDeviceInfo.TYPE_BLE_SPEAKER))
  fun bluetoothMediaConnected(c:Context):Boolean=runCatching{
   val audio=c.getSystemService(AudioManager::class.java)
   // SCO alone is a call route (often a watch), not a Bluetooth media output.
   audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any{isBluetoothMedia(it.type)} ||
    (Build.VERSION.SDK_INT>=33&&audio.getAudioDevicesForAttributes(mediaAttributes()).any{isBluetoothMedia(it.type)})
  }.getOrDefault(false)
  private fun useWatch(c:Context,condition:String):Boolean=Rules.notificationOnly(
   Store.prefs(c).getBoolean("watch_mode",false),
   c.getSystemService(PowerManager::class.java).isInteractive,
   condition=="TEST",bluetoothMediaConnected(c))
  private fun report(c:Context,r:Reservation,condition:String,message:String){if(condition!="TEST")Store.prefs(c).edit().putLong("delivery_revision_${r.id}",r.revision).putString("delivery_${r.id}","${java.time.LocalTime.now().withNano(0)} · $message").apply()}
  fun enqueue(c:Context,r:Reservation,condition:String,date:String){if(condition!="TEST"&&!DeliveryConditions.allowed(c,r,condition,date))return;report(c,r,condition,"자동 알림 시작 요청");try{c.startForegroundService(Intent(c,PlaybackService::class.java).putExtra("reservation",Codec.json(r).toString()).putExtra("condition",condition).putExtra("date",date))}
   catch(e:RuntimeException){
    // Consume fallback delivery too: BOTH retries pending clocks on every location fix.
    if(condition!="TEST"){
     if(!DeliveryConditions.allowed(c,r,condition,date))return
     Store.complete(c,r.id,condition,date)
    }
    report(c,r,condition,"자동 읽기 시작 실패 · 시스템 알림 전달");Store.error(c,"자동 음성 재생을 시작하지 못해 알림으로 전달했습니다.")
    if(useWatch(c,condition)||(!r.voice&&r.soundUri==null))Notices.watchAlert(c,r)
    else Notices.failure(c,r.title,r.message,r.id.hashCode())
   }
  }
  fun test(c:Context,r:Reservation){enqueue(c,r,"TEST",java.time.LocalDate.now().toString())}
 }
 override fun onBind(i:Intent?)=null
 override fun onCreate(){super.onCreate();startForeground(202,Notices.build(this,"playback","NearVoice","알림 준비 중",true))
  lock=getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"NearVoice:playback").apply{acquire(180000)}
  tts=TextToSpeech(this){result->handler.post{
   initialized=true;val language=if(result==TextToSpeech.SUCCESS){if(tts?.voice?.locale?.language==Locale.KOREAN.language)TextToSpeech.LANG_AVAILABLE else tts?.setLanguage(Locale.KOREAN)?:TextToSpeech.ERROR}else TextToSpeech.ERROR
   ttsOk=language>=TextToSpeech.LANG_AVAILABLE
   tts?.setSpeechRate(0.9f);tts?.setPitch(0.95f)
   if(!ttsOk)Store.error(this,"한국어 음성 엔진 또는 음성 데이터가 없습니다. 설정에서 음성 테스트를 확인하세요.")
   tts?.setOnUtteranceProgressListener(object:UtteranceProgressListener(){override fun onStart(id:String?){}
    override fun onDone(id:String?){handler.post{if(id==current)finishCurrent()}}
    @Deprecated("Legacy callback") override fun onError(id:String?){handler.post{if(id==current){Store.error(this@PlaybackService,"음성 읽기에 실패했습니다.");finishCurrent()}}}
   });next()
  }}
  handler.postDelayed({if(!initialized){initialized=true;ttsOk=false;Store.error(this,"음성 엔진 응답이 없습니다.");next()}},10000)
 }
 override fun onStartCommand(i:Intent?,flags:Int,startId:Int):Int {
  if(i==null){stopSelf();return START_NOT_STICKY}
  val r=runCatching{Codec.reservation(JSONObject(i.getStringExtra("reservation")?:""))}.getOrNull()?:run{stopSelf();return START_NOT_STICKY}
  val condition=i.getStringExtra("condition")?:"TEST";val date=i.getStringExtra("date")?:"";val key=Rules.eventKey(r.id,condition,date,r.revision)
  report(this,r,condition,"자동 알림 요청 수신");if(queue.add(key))events[key]=Triple(r,condition,date)
  next();return START_NOT_STICKY
 }
 private fun next(){if(!initialized||current!=null)return
  val key=queue.poll()?:run{stopSelf();return};val event=events[key]?:run{queue.done(key);next();return}
  val (snapshot,condition,date)=event;val state=Store.read(this);val r=if(condition=="TEST")snapshot else state.reservations.find{it.id==snapshot.id}
  if(condition!="TEST"&&(r==null||r.revision!=snapshot.revision||!DeliveryConditions.allowed(this,r,condition,date))){report(this,snapshot,condition,"예약 변경·OFF·날짜·실행 기록 때문에 취소");events.remove(key);queue.done(key);next();return}
  current=key
  report(this,snapshot,condition,"자동 알림 조건 통과 · 재생 준비")
  if(condition!="TEST")Store.complete(this,snapshot.id,condition,date)
  val reservation=r?:snapshot
  if(useWatch(this,condition)){
   WatchBridge.send(this,reservation,key){sent->if(current==key){val freshState=Store.read(this);if(!freshState.enabled||freshState.reservations.none{it.id==reservation.id&&it.enabled&&it.revision==reservation.revision}){finishCurrent();return@send};if(sent){report(this,reservation,condition,"워치 전송 확인");Notices.alert(this,reservation.title,reservation.message,reservation.id.hashCode())}else{report(this,reservation,condition,"워치 음성 전송 불가 · 문자 알림 전달");Notices.watchAlert(this,reservation)};finishCurrent()}};return
  }
  getSystemService(NotificationManager::class.java).notify(202,Notices.build(this,"playback",reservation.title,reservation.message,true))
  Notices.alert(this,reservation.title,reservation.message,reservation.id.hashCode())
  val audio=getSystemService(AudioManager::class.java);val attributes=mediaAttributes()
  report(this,reservation,condition,if(bluetoothMediaConnected(this))"블루투스 미디어 연결 · 휴대폰 음성 경로 사용" else "휴대폰 미디어 음성 경로 사용")
  focus=AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK).setAudioAttributes(attributes).setOnAudioFocusChangeListener{change->if(change==AudioManager.AUDIOFOCUS_LOSS)handler.post{finishCurrent()}}.build()
  audio.requestAudioFocus(focus!!)
  if(reservation.vibration){try{getSystemService(Vibrator::class.java).vibrate(VibrationEffect.createWaveform(longArrayOf(0,250,150,250),-1))}catch(_:SecurityException){}}
  if(reservation.soundUri!=null){try{sound=RingtoneManager.getRingtone(this,Uri.parse(reservation.soundUri));sound?.audioAttributes=attributes;sound?.play()}catch(_:Exception){Store.error(this,"선택한 알림음을 재생할 수 없습니다.")}}
  handler.postDelayed({if(current!=key)return@postDelayed;sound?.stop();sound=null
   if(reservation.voice&&ttsOk){tts?.setAudioAttributes(attributes);val status=tts?.speak(reservation.message,TextToSpeech.QUEUE_FLUSH,Bundle(),key)
    report(this,reservation,condition,if(status==TextToSpeech.SUCCESS)"휴대폰 음성 읽기 요청됨"else"휴대폰 음성 읽기 실패")
    if(status!=TextToSpeech.SUCCESS){Store.error(this,"음성 읽기에 실패했습니다.");finishCurrent()}
    else handler.postDelayed(finishTimeout,120000)
   }else {if(reservation.voice&&!ttsOk)Notices.alert(this,"음성 설정 필요",reservation.message);finishCurrent()}
  },if(reservation.soundUri!=null)1800 else 500)
 }
 private fun finishCurrent(){val key=current?:return;handler.removeCallbacks(finishTimeout);tts?.stop();sound?.stop();sound=null
  focus?.let{getSystemService(AudioManager::class.java).abandonAudioFocusRequest(it)};focus=null;events.remove(key);queue.done(key);current=null;next()
 }
 override fun onDestroy(){handler.removeCallbacksAndMessages(null);tts?.stop();tts?.shutdown();sound?.stop();focus?.let{getSystemService(AudioManager::class.java).abandonAudioFocusRequest(it)}
  lock?.let{if(it.isHeld)it.release()};super.onDestroy()}
}
