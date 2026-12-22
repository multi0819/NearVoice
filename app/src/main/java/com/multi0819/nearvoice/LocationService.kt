package com.multi0819.nearvoice
import android.Manifest
import android.app.*
import android.content.*
import android.content.pm.PackageManager
import android.location.*
import android.os.*
import java.time.LocalDate
@android.annotation.SuppressLint("MissingPermission")
class LocationService:Service(),LocationListener {
 private lateinit var manager:LocationManager
 private var tracker=EntryTracker()
 private var intervalMillis=0L
 private val handler=Handler(Looper.getMainLooper())
 private val checkFix=Runnable{
  val l=latest
  val locationOn=if(Build.VERSION.SDK_INT>=28)manager.isLocationEnabled else manager.isProviderEnabled(LocationManager.GPS_PROVIDER)||manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
  if(ScanSettings.active(this)&&(!locationOn||l==null||!l.hasAccuracy()||!Rules.locationUsable(SystemClock.elapsedRealtimeNanos()-l.elapsedRealtimeNanos,l.accuracy.toDouble())))
   reportUnavailable(this,"예약 시각에 정확한 위치를 확인하지 못했습니다. 위치 설정과 GPS 수신 상태를 확인하세요.")
 }
 private val refreshReceiver=object:BroadcastReceiver(){override fun onReceive(c:Context,i:Intent){refreshDetection(i.getBooleanExtra("force_fix",false))}}
 companion object {
  @Volatile var running=false
  @Volatile var latest:Location?=null
  @Volatile var status="위치 감지 OFF"
  fun permitted(c:Context)=c.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)==PackageManager.PERMISSION_GRANTED
  const val RECOVERY_NOTICE=304
  fun backgroundPermitted(c:Context)=Build.VERSION.SDK_INT<29||c.checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION)==PackageManager.PERMISSION_GRANTED
  fun start(c:Context){c.startForegroundService(Intent(c,LocationService::class.java))}
  fun reportUnavailable(c:Context,message:String){
   if(Store.prefs(c).getString("location_recovery_error",null)==message)return
   Store.prefs(c).edit().putString("location_recovery_error",message).apply()
   Notices.failure(c,"NearVoice · 위치 알림 확인",message,RECOVERY_NOTICE)
  }
  fun clearUnavailable(c:Context){
   if(!Store.prefs(c).contains("location_recovery_error"))return
   Store.prefs(c).edit().remove("location_recovery_error").apply()
   c.getSystemService(NotificationManager::class.java).cancel(RECOVERY_NOTICE)
  }
  fun recover(c:Context,forceFix:Boolean=false){
   val state=Store.read(c)
   if(!state.enabled||!state.reservations.any{it.enabled&&it.trigger!="TIME"}||!ScanSettings.active(c))return
   if(running){
    if(forceFix)c.sendBroadcast(Intent(ScanSettings.ACTION).setPackage(c.packageName).putExtra("force_fix",true))
    return
   }
   if(!permitted(c)||!backgroundPermitted(c)){
    reportUnavailable(c,"자동 위치 감지를 복구할 수 없습니다. NearVoice 위치 권한을 항상 허용으로 설정하세요.");return
   }
   try{c.startForegroundService(Intent(c,LocationService::class.java).putExtra("force_fix",forceFix))}
   catch(_:RuntimeException){reportUnavailable(c,"위치 감지 자동 복구가 제한되었습니다. NearVoice 위치 권한과 배터리 설정을 확인하세요.")}
  }
  fun stop(c:Context){c.stopService(Intent(c,LocationService::class.java));clearUnavailable(c)}
 }
 override fun onBind(i:Intent?)=null
 override fun onCreate(){super.onCreate();manager=getSystemService(LocationManager::class.java);registerRefreshReceiver()}
 @android.annotation.SuppressLint("UnspecifiedRegisterReceiverFlag")
 private fun registerRefreshReceiver(){
  // API 33+ has NOT_EXPORTED. Earlier releases are protected by our signature permission.
  val permission="$packageName.SCAN_INTERNAL"
  if(Build.VERSION.SDK_INT>=33)registerReceiver(refreshReceiver,IntentFilter(ScanSettings.ACTION),permission,null,Context.RECEIVER_NOT_EXPORTED)
  else @Suppress("DEPRECATION") registerReceiver(refreshReceiver,IntentFilter(ScanSettings.ACTION),permission,null)
 }
 override fun onStartCommand(i:Intent?,flags:Int,startId:Int):Int {
  if(!Store.read(this).enabled||!permitted(this)||Store.read(this).reservations.none{it.enabled&&it.trigger!="TIME"}){stopSelf();return START_NOT_STICKY}
  try{startForeground(101,Notices.build(this,"monitor","NearVoice · 위치 감지 준비","예약 날짜와 감지 시간대를 확인합니다.",true))}
  catch(_:RuntimeException){reportUnavailable(this,"백그라운드 위치 감지를 시작하지 못했습니다. 위치 권한을 확인하세요.");stopSelf();return START_NOT_STICKY}
  running=true;refreshDetection(i?.getBooleanExtra("force_fix",false)==true);return START_STICKY
 }
 private fun setScanInterval(interval:Long){
  if(interval==intervalMillis)return
  manager.removeUpdates(this)
  intervalMillis=0L
  if(interval==0L)return
  for(provider in listOf(LocationManager.GPS_PROVIDER,LocationManager.NETWORK_PROVIDER)){
   if(provider in manager.allProviders)manager.requestLocationUpdates(provider,interval,0f,this)
  }
  intervalMillis=interval
 }
 private fun refreshDetection(forceFix:Boolean=false){
  if(!Store.read(this).enabled||!permitted(this)||Store.read(this).reservations.none{it.enabled&&it.trigger!="TIME"}){stopSelf();return}
  try{
   val active=ScanSettings.active(this)
   if(!active){setScanInterval(0L);tracker=EntryTracker();status="감지 시간대 / 예약 날짜 대기";getSystemService(NotificationManager::class.java).notify(101,Notices.build(this,"monitor","NearVoice · 위치 감지 쉬는 중","예약 날짜의 감지 구간에서 자동으로 재개합니다.",true));return}
   if(forceFix){setScanInterval(0L);handler.removeCallbacks(checkFix);handler.postDelayed(checkFix,90_000L)}
   setScanInterval(15_000L)
   status="위치 수신 대기";getSystemService(NotificationManager::class.java).notify(101,Notices.build(this,"monitor","NearVoice · 감지 ON","목적지 접근을 확인하고 있습니다.",true))
   val recent=(listOfNotNull(latest)+listOf(LocationManager.GPS_PROVIDER,LocationManager.NETWORK_PROVIDER).mapNotNull{p->runCatching{manager.getLastKnownLocation(p)}.getOrNull()}).filter{it.hasAccuracy()&&Rules.locationUsable(SystemClock.elapsedRealtimeNanos()-it.elapsedRealtimeNanos,it.accuracy.toDouble())}.maxByOrNull{it.elapsedRealtimeNanos}
   if(recent!=null&&(if(Build.VERSION.SDK_INT>=28)manager.isLocationEnabled else manager.isProviderEnabled(LocationManager.GPS_PROVIDER)||manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)))onLocationChanged(recent)
  }catch(_:SecurityException){status="위치 권한 필요";reportUnavailable(this,"위치 감지 권한이 필요합니다.");stopSelf()}
 }
 override fun onLocationChanged(l:Location){
  val s=Store.read(this);if(!s.enabled){stopSelf();return}
  if(!ScanSettings.active(this)){refreshDetection();return}
  if(!l.hasAccuracy()||!Rules.locationUsable(SystemClock.elapsedRealtimeNanos()-l.elapsedRealtimeNanos,l.accuracy.toDouble()))return
  latest=l;clearUnavailable(this);handler.removeCallbacks(checkFix);status="감지 중 · 정확도 ±${l.accuracy.toInt()}m"
  val today=LocalDate.now()
  val currentKeys=s.reservations.map{"${it.id}:${it.revision}"}.toSet();tracker.retain(currentKeys)
  s.reservations.forEach{r->val p=r.place?:return@forEach;if(!r.enabled||r.trigger=="TIME")return@forEach
   val result=FloatArray(1);Location.distanceBetween(l.latitude,l.longitude,p.latitude,p.longitude,result)
   val e=tracker.update(r.id,r.revision,result[0].toDouble(),r.radius,today.toString())
   Store.prefs(this).edit().putLong("location_check_revision_${r.id}",r.revision).putString("location_check_${r.id}","${java.time.LocalTime.now().withNano(0)} · 거리 ${result[0].toInt()}m / 반경 ${r.radius.toInt()}m\n${Rules.locationDiagnostic(r,today,result[0].toDouble(),e)}").apply()
   if(r.trigger=="BOTH"){
    if(result[0].toDouble()<=r.radius)Rules.combinedDue(r,java.time.ZonedDateTime.now()).forEach{occurrence->PlaybackService.enqueue(this,r,"TIME",occurrence)}
   }else if(e.fire&&Rules.locationAllowed(r,today))PlaybackService.enqueue(this,r,"LOCATION",today.toString())
  }
  // Keep the proven short interval during active reservation windows, also when stationary.
 }
 override fun onProviderDisabled(provider:String){status="위치 신호 대기"}
 override fun onProviderEnabled(provider:String){status="위치 수신 대기"}
 @Deprecated("Legacy callback") override fun onStatusChanged(provider:String?,status:Int,extras:Bundle?){}
 override fun onDestroy(){handler.removeCallbacksAndMessages(null);unregisterReceiver(refreshReceiver);manager.removeUpdates(this);running=false;latest=null;status="위치 감지 OFF";super.onDestroy()}
}
