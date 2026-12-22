package com.multi0819.nearvoice
import android.app.*
import android.content.*
import android.net.Uri
import android.os.Build
import java.time.*
@android.annotation.SuppressLint("MissingPermission")
object TimeScheduler {
 fun exactAllowed(c:Context)=Build.VERSION.SDK_INT<31||c.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()
 private fun pending(c:Context,uri:String,flags:Int,revision:Long=0,date:String=""):PendingIntent? = PendingIntent.getBroadcast(c,0,
  Intent(c,AlarmReceiver::class.java).setAction("TIME").setData(Uri.parse(uri)).putExtra("revision",revision).putExtra("date",date),flags or PendingIntent.FLAG_IMMUTABLE)
 private fun key(r:Reservation,t:ZonedDateTime)=Uri.Builder().scheme("nearvoice").authority("time").appendPath(r.id).appendPath(r.revision.toString()).appendPath("${t.toLocalDate()}@${t.toLocalTime()}").build().toString()
 private fun cancel(c:Context,am:AlarmManager,uri:String){pending(c,uri,PendingIntent.FLAG_NO_CREATE)?.let{pi->am.cancel(pi);pi.cancel()}}
 @Synchronized fun consumed(c:Context,uri:String){val p=Store.prefs(c);p.edit().putStringSet("scheduled",p.getStringSet("scheduled",emptySet()).orEmpty()-uri).commit()}
 @Synchronized fun reconcile(c:Context,rebuild:Boolean=false){
  val p=Store.prefs(c);val am=c.getSystemService(AlarmManager::class.java);val state=Store.read(c);val now=ZonedDateTime.now()
  val previous=p.getStringSet("scheduled",emptySet()).orEmpty().toSet()
  val keys=mutableSetOf<String>()
  if(state.enabled && exactAllowed(c)){
   // Keep another reservation's already-due alarm until its own receiver consumes it.
   // Saving/completing a different reservation must not cancel an alarm at the same minute.
   if(!rebuild)previous.forEach{uri->
    val parts=Uri.parse(uri).pathSegments
    if(parts.size==3){
     val r=state.reservations.find{it.id==parts[0]}
     val revision=parts[1].toLongOrNull()
     if(revision!=null&&Rules.keepDueAlarm(r,state.enabled,parts[2],revision,now)&&pending(c,uri,PendingIntent.FLAG_NO_CREATE)!=null)keys.add(uri)
    }
   }
   state.reservations.forEach{r->Rules.nextTime(r,now)?.let{t->
    val uri=key(r,t)
    try{
     if(rebuild||uri !in previous||pending(c,uri,PendingIntent.FLAG_NO_CREATE)==null){
      val pi=pending(c,uri,PendingIntent.FLAG_UPDATE_CURRENT,r.revision,"${t.toLocalDate()}@${t.toLocalTime()}")!!
      am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP,t.toInstant().toEpochMilli(),pi)
     }
     keys.add(uri)
    }catch(_:SecurityException){Store.error(c,"정확한 알람 권한이 필요합니다.")}
   }}
  }else if(state.enabled&&state.reservations.any{it.enabled}){
   Store.error(c,"정확한 알람 권한이 필요합니다.")
  }
  (previous-keys).forEach{cancel(c,am,it)}
  p.edit().putStringSet("scheduled",keys).commit()
  val boundaryIntent=Intent(c,AlarmReceiver::class.java).setAction("LOCATION_WINDOW").setData(Uri.parse("nearvoice://scan-window"))
  val boundary=PendingIntent.getBroadcast(c,701,boundaryIntent,PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
  if(state.enabled&&state.reservations.any{it.enabled&&it.trigger!="TIME"}&&exactAllowed(c)){
   val next=ScanWindows.nextBoundary(ScanSettings.restricted(c),ScanSettings.windows(c),now)
   val recovery=if(ScanSettings.active(c))minOf(next,now.plusMinutes(15)) else next
   // Do not postpone an already-planned recovery on every save or completion.
   val old=p.getLong("scan_boundary_at",0L);val wanted=recovery.toInstant().toEpochMilli()
   if(rebuild||old<=now.toInstant().toEpochMilli()||wanted<old){
    try{am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP,wanted,boundary);p.edit().putLong("scan_boundary_at",wanted).apply()}
    catch(_:SecurityException){Store.error(c,"감지 시간대 자동 재개에 정확한 알람 권한이 필요합니다.")}
   }
  }else{am.cancel(boundary);p.edit().remove("scan_boundary_at").apply()}
  c.sendBroadcast(Intent(ScanSettings.ACTION).setPackage(c.packageName))
 }
}
class AlarmReceiver:BroadcastReceiver(){override fun onReceive(c:Context,i:Intent){
 if(i.action=="LOCATION_WINDOW"){
  Store.prefs(c).edit().remove("scan_boundary_at").apply()
  TimeScheduler.reconcile(c);LocationService.recover(c);return
 }
 if(i.action=="android.intent.action.SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED"){TimeScheduler.reconcile(c,true);LocationService.recover(c);return}
 if(i.action!="TIME")return
 val uri=i.data?:return
 val id=uri.pathSegments.firstOrNull()?:return
 val date=i.getStringExtra("date")?:return;val revision=i.getLongExtra("revision",-1)
 TimeScheduler.consumed(c,uri.toString())
 val s=Store.read(c);val r=s.reservations.find{it.id==id};val now=ZonedDateTime.now()
 if(r!=null&&Rules.keepDueAlarm(r,s.enabled,date,revision,now)){
  if(DeliveryConditions.allowed(c,r,"TIME",date))PlaybackService.enqueue(c,r,"TIME",date)
  // A combined reminder must actively obtain a new fix when the cached one cannot deliver.
  else if(r.trigger=="BOTH"&&ScanSettings.active(c))LocationService.recover(c,true)
 }
 TimeScheduler.reconcile(c)
}}
class BootReceiver:BroadcastReceiver(){override fun onReceive(c:Context,i:Intent){
 TimeScheduler.reconcile(c,true);LocationService.recover(c)
}}
