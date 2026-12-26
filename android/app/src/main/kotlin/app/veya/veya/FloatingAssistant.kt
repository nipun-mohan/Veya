package app.veya.veya

import android.accessibilityservice.AccessibilityService
import android.animation.ValueAnimator
import android.content.*
import android.content.pm.PackageManager
import android.graphics.*
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import android.hardware.*
import android.os.*
import android.view.*
import android.view.accessibility.*
import android.view.animation.OvershootInterpolator
import android.widget.*
import com.google.android.gms.tasks.Tasks
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import kotlin.math.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

class FloatingAssistant : AccessibilityService(), SensorEventListener {
 companion object {
  var instance: FloatingAssistant? = null
  private const val SILENCE_TIMEOUT_MS = 20_000L
  private const val VOICE_ACTIVITY_THRESHOLD = 900
  // Firebase ID tokens are valid for one hour. Refresh before the boundary so
  // the assistant never has to interrupt a recording to recover a session.
  private const val TOKEN_REFRESH_INTERVAL_MINUTES = 55L
  private const val TOKEN_FORCE_REFRESH_AFTER_MS = 45 * 60 * 1_000L
 }
 private val main = Handler(Looper.getMainLooper())
 private val worker = Executors.newSingleThreadExecutor()
 private val tokenWorker = Executors.newSingleThreadScheduledExecutor()
 private var tokenRefreshTask: ScheduledFuture<*>? = null
 private val httpClient by lazy {
  OkHttpClient.Builder()
   .connectTimeout(15, TimeUnit.SECONDS)
   .readTimeout(90, TimeUnit.SECONDS)
   .build()
 }
 private val streamClient by lazy {
  // A long dictation can legitimately outlive the REST timeout. Keep the
  // realtime channel alive until Sarvam emits its explicit final response.
  OkHttpClient.Builder()
   .connectTimeout(15, TimeUnit.SECONDS)
   .readTimeout(0, TimeUnit.MILLISECONDS)
   .pingInterval(20, TimeUnit.SECONDS)
   .build()
 }
 private val prefs by lazy { getSharedPreferences("assistant", MODE_PRIVATE) }
 private val wm by lazy { getSystemService(WINDOW_SERVICE) as WindowManager }
 private var panel: LinearLayout? = null
 private var params: WindowManager.LayoutParams? = null
 private var recorder: MediaRecorder? = null
 private var streamRecorder: AudioRecord? = null
 private var streamSocket: WebSocket? = null
 private var streamRequestId = 0
 private val streamWorker = Executors.newSingleThreadExecutor()
 private var recordingFile: File? = null
 @Volatile private var recordingAmplitude=0
 @Volatile private var lastSuccessfulTokenRefreshAt = 0L
 @Volatile private var lastSpeechAt = 0L
 @Volatile private var heardSpeech = false
 // Read by the PCM worker and written on the accessibility/main thread. A
 // foreground-app change must stop audio delivery before another frame can be
 // sent to the streaming gateway.
 @Volatile private var state = "idle"
 private var hidden = false
 private var openingVeya = false
 private var bubbleHasEdit = false
 private var pendingFocusCheck: Runnable? = null
 private var targetPackage = ""
 private var requestId = 0
 private var pulse: ValueAnimator? = null
 private var hideTarget: TextView? = null
 private var hideTargetParams: WindowManager.LayoutParams? = null
 private val ink = Color.rgb(35, 8, 67)
 private val lime = Color.rgb(217, 242, 145)
 private val lavender = Color.rgb(236, 241, 230)
 private val teal = Color.rgb(61, 25, 92)
 private val mango = Color.rgb(255, 138, 32)
 private val reviewSurface = Color.rgb(16, 18, 19)
 private val reviewCard = Color.rgb(23, 25, 26)
 private var x = 20; private var y = 300
 private var sensor: SensorManager? = null
 private var lastShake = 0L
 private val amplitudeTicker = object : Runnable {
  override fun run() {
   if (state != "recording") return
   recordingAmplitude = runCatching { recorder?.maxAmplitude ?: recordingAmplitude }.getOrDefault(recordingAmplitude)
   main.postDelayed(this, 60)
  }
 }
 private val silenceWatcher = object : Runnable {
  override fun run() {
   if (state != "recording") return
   if (SystemClock.elapsedRealtime() - lastSpeechAt >= SILENCE_TIMEOUT_MS) {
    Log.i("VeyaAssistant", "Ending realtime stream after $SILENCE_TIMEOUT_MS ms of silence")
    if (heardSpeech) {
     // Preserve what the user dictated and ask Sarvam to finalize it.
     finishRecording()
    } else {
     // Never show a failed-processing state for an untouched microphone.
     cancel()
     bubble()
    }
    return
   }
   main.postDelayed(this, 1_000)
  }
 }
 private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
 private fun haptic() {
  val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
   getSystemService(VibratorManager::class.java).defaultVibrator
  } else {
   @Suppress("DEPRECATION") getSystemService(VIBRATOR_SERVICE) as Vibrator
  }
  if (!vibrator.hasVibrator()) return
  if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
   vibrator.vibrate(VibrationEffect.createOneShot(24, VibrationEffect.DEFAULT_AMPLITUDE))
  } else {
   @Suppress("DEPRECATION") vibrator.vibrate(24)
  }
 }
 override fun onServiceConnected() {
  // AccessibilityService can start without Flutter ever creating an Activity.
  // Initialise Firebase explicitly so its persisted Auth session is available.
  FirebaseApp.initializeApp(applicationContext)
  instance = this
  sensor = getSystemService(SENSOR_SERVICE) as SensorManager
  sensor?.registerListener(this, sensor?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER), SensorManager.SENSOR_DELAY_UI)
  startTokenMaintenance()
  refresh()
  if (prefs.getBoolean("returnToVeyaAfterAccessibility", false)) {
   prefs.edit().remove("returnToVeyaAfterAccessibility").apply()
   main.postDelayed({
    packageManager.getLaunchIntentForPackage(packageName)?.apply {
     addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
     startActivity(this)
    }
   }, 350)
  }
 }
 override fun onAccessibilityEvent(event: AccessibilityEvent?) {
  refresh()
 }
 override fun onInterrupt() { cancel(); remove() }
 override fun onDestroy() {
  clearFocusCheck()
  tokenRefreshTask?.cancel(false)
  tokenWorker.shutdownNow()
  sensor?.unregisterListener(this); cancel(); remove(); worker.shutdownNow(); streamWorker.shutdownNow(); instance = null
  if (prefs.getBoolean("returnToVeyaAfterDisable", false)) {
   prefs.edit().remove("returnToVeyaAfterDisable").apply()
   main.postDelayed({
    packageManager.getLaunchIntentForPackage(packageName)?.apply {
     addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
     startActivity(this)
    }
   }, 350)
  }
  super.onDestroy()
 }
 override fun onSensorChanged(e: SensorEvent) {
  val force = sqrt(e.values[0]*e.values[0] + e.values[1]*e.values[1] + e.values[2]*e.values[2]) / SensorManager.GRAVITY_EARTH
  if (hidden && force > 2.35f && SystemClock.uptimeMillis() - lastShake > 900) { lastShake=SystemClock.uptimeMillis(); restore() }
 }
 override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
 fun restore() { hidden = false; refresh() }
 private fun applicationRoot(): AccessibilityNodeInfo? {
  val active = rootInActiveWindow
  val windowList = windows
  val activeWindow = active?.let { node -> windowList.firstOrNull { it.id == node.windowId } }
  if (active != null && (activeWindow == null || activeWindow.type == AccessibilityWindowInfo.TYPE_APPLICATION)) return active
  // The keyboard or our overlay can temporarily be the active window. Use the
  // foreground application window instead of treating the IME as a new app.
  return windowList.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.isActive }?.root
   ?: windowList.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.isFocused }?.root
   ?: windowList.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }?.root
 }
 private fun clearFocusCheck() {
  pendingFocusCheck?.let { main.removeCallbacks(it) }
  pendingFocusCheck = null
 }
 private fun scheduleFocusCheck() {
  if (pendingFocusCheck != null) return
  val expectedTarget = targetPackage
  val check = Runnable {
   pendingFocusCheck = null
   if (targetPackage != expectedTarget || state == "idle") return@Runnable
   val current = applicationRoot()
   val currentPackage = current?.packageName?.toString()
   val focus = current?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
   if (currentPackage != expectedTarget || focus?.isPassword == true ||
       (state == "recording" && focus?.isEditable != true)) {
    Log.i("VeyaAssistant", "Closing assistant after confirmed focus change")
    cancel(); remove(); targetPackage = ""
   }
  }
  pendingFocusCheck = check
  main.postDelayed(check, 1500)
 }
 fun refresh() {
  val root = applicationRoot() ?: run {
   if (state != "idle") scheduleFocusCheck()
   return
  }
  val pkg = root.packageName?.toString() ?: return
  if (openingVeya) {
   if (pkg == packageName) openingVeya = false
   return
  }
  val allowed = prefs.getStringSet("allowedApps", emptySet())!!.contains(pkg)
  val focus = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
  if (state != "idle" && targetPackage.isNotBlank()) {
   if (pkg != targetPackage || focus?.isPassword == true) {
    scheduleFocusCheck()
    return
   }
   // Result controls and Gmail's composer can temporarily remove input focus.
   // Keep the result open in the same app; check recording focus after a delay.
   if (state == "results" || state == "generating" || state == "error") {
    clearFocusCheck()
    return
   }
   if (state == "recording" && focus?.isEditable != true) {
    scheduleFocusCheck()
    return
   }
   clearFocusCheck()
  }
  if (!allowed || focus?.isPassword == true || focus?.isEditable != true) {
   // A back press can leave a WhatsApp chat for its conversation list without
   // changing the package name. There is no longer a message field to serve,
   // so do not leave microphone capture or the realtime stream running.
   if (state == "recording") {
    Log.i("VeyaAssistant", "Stopping recording because the target message field is gone")
    cancel()
    remove()
    targetPackage = ""
    return
   }
   if (pkg != packageName) { cancel(); remove() }
   return
  }
  if (hidden) return
  if (panel != null && targetPackage != pkg && pkg != packageName) { cancel(); remove() }
  if (panel == null && focus?.isEditable == true) { targetPackage = pkg; bubble() }
  else if (state == "idle" && panel != null && bubbleHasEdit != focusedText(focus).isNotEmpty()) { bubble() }
 }
 private fun focusedText(node: AccessibilityNodeInfo?): String {
  if (node == null || !node.isEditable || node.isPassword ||
      (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && node.isShowingHintText)) return ""
  val value = node.text?.toString() ?: return ""
  val visible = value.trim()
  val hint = node.hintText?.toString()?.trim().orEmpty()
  val description = node.contentDescription?.toString()?.trim().orEmpty()
  // Some apps expose the composer hint as text without marking it as a hint.
  val placeholder = listOf("message", "type a message", "write a message")
   .any { visible.equals(it, ignoreCase = true) }
  if (visible.isEmpty() || (hint.isNotEmpty() && visible == hint) ||
      (description.isNotEmpty() && visible == description) || placeholder) return ""
  return value
 }
 private fun background() = GradientDrawable().apply { setColor(ink); cornerRadius = dp(24).toFloat() }
 private fun recorderBackground() = GradientDrawable().apply {
  setColor(Color.rgb(255, 249, 240)); cornerRadius = dp(30).toFloat()
  setStroke(dp(1), Color.rgb(232, 218, 202))
 }
 private fun responseBackground() = GradientDrawable(
  // A deliberately visible version of the Home screen's Ready-to-go gradient.
  // The third stop gives the compact overlay depth instead of reading as flat
  // charcoal in dimmed apps.
  GradientDrawable.Orientation.TL_BR,
  intArrayOf(Color.rgb(20, 5, 39), Color.rgb(39, 12, 73), Color.rgb(61, 24, 108)),
 ).apply {
  cornerRadius = dp(20).toFloat()
 }
 private fun text(value: String, size: Float = 14f) = TextView(this).apply {
  text = value; textSize = size; setTextColor(lime); gravity = Gravity.CENTER; setPadding(dp(12), dp(10), dp(12), dp(10))
 }
 private fun button(value: String, action: () -> Unit) = text(value).apply { setOnClickListener { action() } }
 private fun circle(value:String, fillColor:Int, textColor:Int, action:()->Unit) = TextView(this).apply {
  text=value; textSize=23f; setTextColor(textColor); gravity=Gravity.CENTER
  background=GradientDrawable().apply { setColor(fillColor); shape=GradientDrawable.OVAL }
  setOnClickListener { haptic(); action() }
 }
 private fun doneCircle(fillColor: Int, action: () -> Unit) = object : View(this) {
  private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = fillColor }
  private val check = Paint(Paint.ANTI_ALIAS_FLAG).apply {
   color = ink; style = Paint.Style.STROKE; strokeWidth = dp(2).toFloat(); strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
  }
  init { setOnClickListener { haptic(); action() } }
  override fun onDraw(canvas: Canvas) {
   val r = min(width, height) / 2f
   canvas.drawCircle(width / 2f, height / 2f, r, fill)
   val path = Path().apply {
    moveTo(width * .34f, height * .53f)
    lineTo(width * .45f, height * .64f)
    lineTo(width * .67f, height * .39f)
   }
   canvas.drawPath(path, check)
  }
 }
 private fun removeHideTarget() { hideTarget?.let { runCatching { wm.removeView(it) } }; hideTarget=null; hideTargetParams=null }
 private fun showHideTarget() {
  if(hideTarget!=null || state!="idle") return
  val target=TextView(this).apply {
   text="↓  Hide"; textSize=13f; gravity=Gravity.CENTER; setTextColor(Color.WHITE); setTypeface(null,Typeface.BOLD)
   background=GradientDrawable().apply { setColor(Color.argb(224,23,63,56)); cornerRadius=dp(26).toFloat() }
  }
  val lp=WindowManager.LayoutParams(dp(126),dp(52),WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
   WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,PixelFormat.TRANSLUCENT).apply { gravity=Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL; y=dp(34) }
  hideTarget=target; hideTargetParams=lp; wm.addView(target,lp)
 }
 private fun remove() { pulse?.cancel(); pulse = null; removeHideTarget(); panel?.let { runCatching { wm.removeView(it) } }; panel = null }
 private fun show(width: Int, content: (LinearLayout) -> Unit) {
  remove()
  val view = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = background(); elevation = dp(10).toFloat(); setPadding(dp(6),dp(6),dp(6),dp(6)) }
  val lp = WindowManager.LayoutParams(dp(width), WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
   WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL, PixelFormat.TRANSLUCENT)
  lp.gravity = Gravity.TOP or Gravity.LEFT
  lp.x = x.coerceIn(0, max(0, resources.displayMetrics.widthPixels - dp(width))); lp.y = y
  panel = view; params = lp; content(view); wm.addView(view, lp)
 }
 private inner class MovableResultSheet : LinearLayout(this@FloatingAssistant) {
  private val touchSlop = ViewConfiguration.get(this@FloatingAssistant).scaledTouchSlop
  private var startX = 0f
  private var startY = 0f
  private var initialX = 0
  private var initialY = 0
  private var dragging = false
  private var gestureStartsInText = false
  var resultScrollArea: View? = null

  private fun begin(event: MotionEvent) {
   startX = event.rawX; startY = event.rawY
   initialX = params?.x ?: 0; initialY = params?.y ?: 0
   dragging = false
   resultScrollArea?.let { area ->
    gestureStartsInText = event.x >= area.left && event.x <= area.right &&
     event.y >= area.top && event.y <= area.bottom
   } ?: run { gestureStartsInText = false }
  }
  private fun move(event: MotionEvent) {
   val lp = params ?: return
   lp.x = (initialX + event.rawX - startX).toInt().coerceIn(
    0, max(0, resources.displayMetrics.widthPixels - lp.width),
   )
   lp.y = (initialY + event.rawY - startY).toInt().coerceIn(
    dp(8), max(dp(8), resources.displayMetrics.heightPixels - (panel?.height ?: dp(60))),
   )
   panel?.let { wm.updateViewLayout(it, lp) }
  }
  override fun onInterceptTouchEvent(event: MotionEvent): Boolean = when (event.actionMasked) {
   MotionEvent.ACTION_DOWN -> { begin(event); false }
   MotionEvent.ACTION_MOVE -> {
    if (gestureStartsInText) {
     false
    } else {
     if (!dragging && hypot(event.rawX - startX, event.rawY - startY) > touchSlop) {
      dragging = true
      move(event)
     }
     dragging
    }
   }
   MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> dragging
   else -> dragging
  }
  override fun onTouchEvent(event: MotionEvent): Boolean {
   when (event.actionMasked) {
    MotionEvent.ACTION_DOWN -> begin(event)
    MotionEvent.ACTION_MOVE -> {
     if (gestureStartsInText) return true
     if (!dragging && hypot(event.rawX - startX, event.rawY - startY) > touchSlop) dragging = true
     if (dragging) move(event)
    }
    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> dragging = false
   }
   return true
  }
 }
 private inner class MiniWaveMark : View(this@FloatingAssistant) {
  private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = mango }
  private val mark = Paint(Paint.ANTI_ALIAS_FLAG).apply {
   color = Color.rgb(19,20,21); strokeWidth = dp(3).toFloat(); strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND; style = Paint.Style.STROKE
  }
  override fun onDraw(canvas: Canvas) {
   val size=min(width,height).toFloat(); val cx=width/2f; val cy=height/2f
   canvas.drawCircle(cx,cy,size*.47f,fill)
   val v=Path().apply { moveTo(cx-size*.22f,cy-size*.13f); lineTo(cx,cy+size*.20f); lineTo(cx+size*.22f,cy-size*.13f) }
   canvas.drawPath(v,mark)
   canvas.drawLine(cx-size*.18f,cy+size*.25f,cx+size*.18f,cy+size*.25f,mark)
  }
 }
 private inner class StyleGlyph(private val kind: String, private val nativeGlyph: String = "") : View(this@FloatingAssistant) {
  private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style=Paint.Style.STROKE; strokeWidth=dp(2).toFloat(); strokeCap=Paint.Cap.ROUND; strokeJoin=Paint.Join.ROUND }
  private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign=Paint.Align.CENTER; setTypeface(Typeface.DEFAULT_BOLD) }
  private var selectedAt = 0L
  var active = false
   set(value) { field=value; if(value) selectedAt=SystemClock.uptimeMillis(); invalidate() }
  override fun onDraw(canvas: Canvas) {
   val animateFor=(SystemClock.uptimeMillis()-selectedAt).coerceAtMost(260)
   val pulse=if(active) sin(animateFor / 260.0 * Math.PI).toFloat()*.10f else 0f
   val color=if(active) Color.rgb(26,20,9) else Color.rgb(238,239,235)
   line.color=color; fill.color=color
   canvas.save(); canvas.scale(1f+pulse,1f+pulse,width/2f,height/2f)
   val cx=width/2f; val cy=height/2f; val u=min(width,height).toFloat()
   when(kind) {
    "casual" -> {
     canvas.drawRoundRect(RectF(cx-u*.29f,cy-u*.22f,cx+u*.29f,cy+u*.22f),u*.13f,u*.13f,line)
     canvas.drawLine(cx-u*.10f,cy+u*.22f,cx-u*.18f,cy+u*.32f,line)
     listOf(-.09f,0f,.09f).forEach { offset -> canvas.drawLine(cx-u*.13f,cy+u*offset,cx+u*.13f,cy+u*offset,line) }
    }
    "formal" -> {
     val page=Path().apply {
      moveTo(cx-u*.22f,cy-u*.30f); lineTo(cx+u*.08f,cy-u*.30f); lineTo(cx+u*.22f,cy-u*.16f)
      lineTo(cx+u*.22f,cy+u*.30f); lineTo(cx-u*.22f,cy+u*.30f); close()
     }
     canvas.drawPath(page,line)
     canvas.drawLine(cx+u*.08f,cy-u*.30f,cx+u*.08f,cy-u*.16f,line)
     canvas.drawLine(cx+u*.08f,cy-u*.16f,cx+u*.22f,cy-u*.16f,line)
     listOf(-.06f,.08f,.20f).forEach { offset -> canvas.drawLine(cx-u*.12f,cy+u*offset,cx+u*.11f,cy+u*offset,line) }
    }
    else -> {
     canvas.drawCircle(cx,cy,u*.27f,line)
     canvas.drawOval(RectF(cx-u*.12f,cy-u*.27f,cx+u*.12f,cy+u*.27f),line)
     canvas.drawLine(cx-u*.25f,cy,cx+u*.25f,cy,line)
    }
   }
   canvas.restore()
  if(active && animateFor<260) postInvalidateDelayed(16)
 }
}
 private inner class CopyGlyph : View(this@FloatingAssistant) {
  private val line=Paint(Paint.ANTI_ALIAS_FLAG).apply {
   color=Color.rgb(238,239,235); style=Paint.Style.STROKE; strokeWidth=dp(2).toFloat()
   strokeJoin=Paint.Join.ROUND
  }
  override fun onDraw(canvas: Canvas) {
   val u=min(width,height).toFloat(); val inset=u*.25f; val offset=u*.13f
   canvas.drawRoundRect(RectF(inset-offset,inset+offset,u-inset-offset,u-inset+offset),u*.10f,u*.10f,line)
   canvas.drawRoundRect(RectF(inset+offset,inset-offset,u-inset+offset,u-inset-offset),u*.10f,u*.10f,line)
  }
 }
  private inner class CloseGlyph : View(this@FloatingAssistant) {
  private val line=Paint(Paint.ANTI_ALIAS_FLAG).apply {
   color=Color.rgb(238,239,235); style=Paint.Style.STROKE; strokeWidth=dp(3).toFloat()
   strokeCap=Paint.Cap.ROUND
  }
  override fun onDraw(canvas: Canvas) {
   val inset=min(width,height)*.28f
   canvas.drawLine(inset,inset,width-inset,height-inset,line)
   canvas.drawLine(width-inset,inset,inset,height-inset,line)
  }
 }
 private fun showResultSheet(content: (LinearLayout) -> Unit) {
  // Remove the recording overlay before replacing the tracked panel. Leaving
  // it attached creates an invisible touch-blocking window after closing.
  remove()
  // Cover the existing IME instead of dismissing it. The focused app and its
  // keyboard remain in place, so removing this overlay reveals the keyboard.
  val keyboard = windows.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
  val bounds = Rect()
  keyboard?.getBoundsInScreen(bounds)
  val screen = resources.displayMetrics
  val usableKeyboard = !bounds.isEmpty && bounds.width() > 0 && bounds.height() > 0
  val sheetWidth = if (usableKeyboard) bounds.width() else screen.widthPixels
  val sheetHeight = if (usableKeyboard) bounds.height() else (screen.heightPixels * .40f).toInt()
  val view = LinearLayout(this).apply {
   orientation = LinearLayout.VERTICAL
   setBackgroundColor(Color.rgb(18, 10, 27))
   setPadding(dp(10), dp(8), dp(10), dp(8))
  }
  content(view)
  val lp = WindowManager.LayoutParams(
   sheetWidth, sheetHeight, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
   WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
   PixelFormat.TRANSLUCENT,
  ).apply {
   gravity = Gravity.TOP or Gravity.LEFT
   x = if (usableKeyboard) bounds.left else 0
   y = if (usableKeyboard) bounds.top else screen.heightPixels - sheetHeight
  }
  panel = view; params = lp; wm.addView(view, lp)
 }
 private fun draggable(view: View, tap: (() -> Unit)? = null) {
  var sx = 0f; var sy = 0f; var ox = 0; var oy = 0; var moved = false; var downAt = 0L
  view.setOnTouchListener { _, e ->
   val lp = params ?: return@setOnTouchListener false
   when(e.actionMasked) {
    MotionEvent.ACTION_DOWN -> { downAt=SystemClock.uptimeMillis(); sx=e.rawX; sy=e.rawY; ox=lp.x; oy=lp.y; moved=false; if(state=="idle") showHideTarget(); view.animate().scaleX(1.08f).scaleY(1.08f).setDuration(100).start() }
    MotionEvent.ACTION_MOVE -> {
     if(hypot(e.rawX-sx,e.rawY-sy)>dp(8)) moved=true
     lp.x=(ox+e.rawX-sx).toInt().coerceIn(0,max(0,resources.displayMetrics.widthPixels-lp.width))
     lp.y=(oy+e.rawY-sy).toInt().coerceIn(0,max(0,resources.displayMetrics.heightPixels-(panel?.height ?: dp(60))))
     panel?.let { wm.updateViewLayout(it,lp) }; x=lp.x; y=lp.y
    }
    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
     view.animate().scaleX(1f).scaleY(1f).setInterpolator(OvershootInterpolator(4f)).setDuration(450).start()
     val droppedOnHide=state=="idle" && moved && e.rawY > resources.displayMetrics.heightPixels-dp(150)
     if(droppedOnHide) { hidden=true; removeHideTarget(); remove(); return@setOnTouchListener true }
     removeHideTarget()
     if (moved) {
      val settledX=lp.x; val settledY=lp.y
      ValueAnimator.ofFloat(0f, 1f).apply {
       duration=520; interpolator=OvershootInterpolator(1.8f)
       addUpdateListener { animation ->
        val p=animation.animatedValue as Float
        lp.x=(settledX + sin(p* Math.PI).toFloat()*dp(11)).toInt()
        lp.y=(settledY - abs(sin(p* Math.PI)).toFloat()*dp(9)).toInt()
        panel?.let { wm.updateViewLayout(it,lp) }
       }
       start()
      }
     }
     if(!moved && e.actionMasked==MotionEvent.ACTION_UP) {
      if(state=="idle" && SystemClock.uptimeMillis()-downAt>600) { hidden=true; remove() } else { haptic(); tap?.invoke() }
     }
    }
   }; true
  }
 }
 private fun bubble() {
  state="idle"; remove()
  val scale=prefs.getFloat("floatingIconScale",1f).coerceIn(.75f,1.35f)
  val opacity=prefs.getFloat("floatingIconOpacity",.9f).coerceIn(.35f,1f)
  val orb = Orb(false)
  bubbleHasEdit = focusedText(applicationRoot()?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)).isNotEmpty()
  // Reserve clear space around the icon so the press/drag scale animation is
  // never clipped by the overlay window.
  val frame = LinearLayout(this).apply {
   orientation=LinearLayout.HORIZONTAL; gravity=Gravity.CENTER; clipChildren=false; clipToPadding=false
   addView(orb, LinearLayout.LayoutParams((dp(54)*scale).roundToInt(), (dp(54)*scale).roundToInt()))
   if (bubbleHasEdit) {
    val edit = object : View(this@FloatingAssistant) {
     private val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = mango; style = Paint.Style.FILL }
     override fun onDraw(canvas: Canvas) {
      val cx = width / 2f; val cy = height / 2f
      val pencil = Path().apply {
       moveTo(cx-dp(9), cy+dp(5)); lineTo(cx+dp(3), cy-dp(7))
       lineTo(cx+dp(7), cy-dp(3)); lineTo(cx-dp(5), cy+dp(9))
       lineTo(cx-dp(10), cy+dp(10)); close()
      }
      val cap = Path().apply {
       moveTo(cx+dp(4), cy-dp(8)); lineTo(cx+dp(6), cy-dp(10))
       quadTo(cx+dp(7), cy-dp(11), cx+dp(8), cy-dp(10))
       lineTo(cx+dp(10), cy-dp(8)); quadTo(cx+dp(11), cy-dp(7), cx+dp(10), cy-dp(6))
       lineTo(cx+dp(8), cy-dp(4)); close()
      }
      canvas.drawPath(pencil, pen); canvas.drawPath(cap, pen)
     }
    }.apply {
     contentDescription = "Improve text"; background = GradientDrawable().apply {
      shape = GradientDrawable.OVAL; setColor(ink); setStroke(dp(1), mango)
     }
     setOnClickListener { haptic(); improveFocusedText() }
    }
    addView(edit, LinearLayout.LayoutParams((dp(42)*scale).roundToInt(), (dp(42)*scale).roundToInt()).apply { leftMargin = dp(4) })
   }
  }
  val width = (dp(if (bubbleHasEdit) 110 else 64)*scale).roundToInt()
  val lp = WindowManager.LayoutParams(width, (dp(64)*scale).roundToInt(), WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
   WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL, PixelFormat.TRANSLUCENT).apply {
    gravity=Gravity.TOP or Gravity.LEFT; x=this@FloatingAssistant.x.coerceIn(0, max(0, resources.displayMetrics.widthPixels-width)); y=this@FloatingAssistant.y
  }
  frame.alpha=opacity
  panel = frame; params = lp
  wm.addView(frame, lp)
  draggable(orb) { startRecording() }
 }
 private inner class Orb(private val active:Boolean): View(this@FloatingAssistant) {
  private val mango=Color.rgb(255, 157, 27)
  private val deepInk=Color.rgb(27, 7, 52)
  private val fill=Paint(Paint.ANTI_ALIAS_FLAG).apply { color=mango }
  private val bar=Paint(Paint.ANTI_ALIAS_FLAG).apply { color=deepInk; strokeWidth=dp(5).toFloat(); strokeCap=Paint.Cap.ROUND }
  override fun onDraw(c:Canvas) {
   // The in-app assistant is the circular companion to the launcher tile:
   // same Mango Ink palette and the same five-bar V-wave geometry.
   val u=min(width.toFloat()/dp(54),height.toFloat()/dp(54))
   fun unit(value:Int)=dp(value)*u
   c.drawCircle(width / 2f, height / 2f, min(width, height) / 2f, fill)
   val time=SystemClock.uptimeMillis()/130.0
   val tops=floatArrayOf(.31f, .44f, .57f, .44f, .31f)
   val baseHeight=height*.31f
   bar.strokeWidth=unit(5)
   for(i in 0..4) {
    val pulse=if(active) (abs(sin(time+i*.8))*unit(5)).toFloat() else 0f
    val xx=width*(.21f+i*.14f)
    val top=height*tops[i]-pulse*.45f
    c.drawLine(xx,top,xx,top+baseHeight+pulse,bar)
   }
   if(active) postInvalidateDelayed(45)
  }
 }
private fun cancel() {
  requestId++
  streamRequestId = -1
  clearFocusCheck()
  main.removeCallbacks(amplitudeTicker); main.removeCallbacks(silenceWatcher)
  streamSocket?.send(JSONObject().put("event", "cancel").toString())
  streamSocket?.close(1000, "cancelled"); streamSocket=null
  streamRecorder?.let { runCatching { it.stop() }; it.release() }; streamRecorder=null
  recorder?.let { runCatching { it.stop() }; it.release() }; recorder=null; recordingFile?.delete(); recordingFile=null
  recordingAmplitude=0; lastSpeechAt=0L; heardSpeech=false; state="idle"
 }
 private fun startRecording() {
  if(state!="idle") return
  if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
   // Runtime permissions need an Activity. This transparent activity shows
   // only Android's microphone prompt over the current app, then closes.
   Intent(this, MicPermissionActivity::class.java).apply {
    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
    startActivity(this)
   }
   return
  }
  try {
   if(prefs.getString("endpoint", "").isNullOrBlank()) error("Set the translation service in Veya Settings.")
   ++requestId
   // Set the state before the asynchronous WebSocket can open.  Previously a
   // quick connection could observe "idle" in onOpen and cancel itself.
   state="recording"
   lastSpeechAt=SystemClock.elapsedRealtime()
   heardSpeech=false
   // Show the recording controls in this frame. A Firebase refresh here used
   // to block the accessibility-service main thread for several seconds,
   // making a tap appear to do nothing before capture began.
   recorderControls(); main.post(amplitudeTicker); main.postDelayed(silenceWatcher,1_000)
   main.post {
    if (state == "recording") {
     try { startSarvamStream(requestId) }
     catch (error: Exception) {
      Log.e("VeyaAssistant", "Could not start audio stream", error)
      cancel(); failure("Could not start the microphone. Please try again.")
     }
    }
   }
  } catch(e: Exception) { Log.e("VeyaAssistant", "Floating recorder startup failed", e); cancel(); failure("Could not start recording. Open Veya once, then try again.") }
 }

 private fun startSarvamStream(id: Int) {
  val endpoint=prefs.getString("endpoint", "")!!.trimEnd('/')
  val language=prefs.getString("language","en-IN")!!
  val streamEndpoint=when {
   endpoint.startsWith("https://") -> "wss://${endpoint.removePrefix("https://")}"
   endpoint.startsWith("http://") -> "ws://${endpoint.removePrefix("http://")}"
   else -> endpoint
  }
  val bufferSize=AudioRecord.getMinBufferSize(
   16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
  ).coerceAtLeast(3200)
  streamRecorder=AudioRecord(
   MediaRecorder.AudioSource.MIC, 16000, AudioFormat.CHANNEL_IN_MONO,
   AudioFormat.ENCODING_PCM_16BIT, bufferSize * 2,
  )
  if(streamRecorder?.state != AudioRecord.STATE_INITIALIZED) error("Could not start the microphone.")
  streamRequestId=id
  val audio=streamRecorder ?: return
  // Capture starts immediately; obtaining or refreshing an Auth token happens
  // off the accessibility-service main thread.
  runCatching { audio.startRecording() }.onFailure { error ->
   Log.e("VeyaAssistant", "PCM recorder startup failed", error)
   cancel(); failure("Could not start the microphone.")
   return
  }
  openSarvamStream(id, "$streamEndpoint/stream?source_language=${java.net.URLEncoder.encode(language, "UTF-8")}", audio)
 }

 private fun openSarvamStream(id: Int, url: String, audio: AudioRecord, forceRefresh: Boolean = false) {
  tokenWorker.execute {
   val token=activeFirebaseToken(forceRefresh)
   if (id != streamRequestId || state != "recording" || streamRecorder !== audio) return@execute
   if (token.isNullOrBlank()) {
    main.post {
     if (id == streamRequestId && state == "recording") {
      cancel()
      failure("Your Veya sign-in has expired. Open Veya and sign in again.")
     }
    }
    return@execute
   }
   val request=Request.Builder().url(url).header("Authorization", "Bearer $token").build()
   val socket=streamClient.newWebSocket(request, object : WebSocketListener() {
    override fun onOpen(socket: WebSocket, response: Response) {
     if(id != streamRequestId || state != "recording") {
      socket.send(JSONObject().put("event", "cancel").toString()); socket.close(1000,"cancelled"); return
     }
     // Do not send PCM until the WebSocket upgrade has completed. Calling
     // send() while OkHttp is still connecting returns false; that was most
     // visible after the service had been idle, when the first connection can
     // take longer and Sarvam consequently received an empty stream.
     streamWorker.execute { pumpStreamAudio(id, audio, socket) }
    }
    override fun onMessage(socket: WebSocket, text: String) {
     val data=runCatching { JSONObject(text) }.getOrNull() ?: return
     when(data.optString("type")) {
      "partial" -> Log.d("VeyaAssistant", "Sarvam partial: ${data.optString("text")}")
      "result" -> main.post {
       if(id == streamRequestId) { streamSocket=null; results(data) }
      }
      "error" -> main.post {
       if(id == streamRequestId) { cancel(); failure(data.optString("message", "We couldn't process that recording. Please try again.")) }
      }
     }
    }
    override fun onFailure(socket: WebSocket, throwable: Throwable, response: Response?) {
     Log.e("VeyaAssistant", "Sarvam stream failed (HTTP ${response?.code})", throwable)
     // A token may have expired between the scheduled refresh and the socket
     // handshake. Refresh it silently and retry this same recording once.
     if ((response?.code == 401 || response?.code == 403) && !forceRefresh) {
      if (id == streamRequestId && state == "recording") {
       streamSocket=null
       openSarvamStream(id, url, audio, forceRefresh = true)
      }
      return
     }
     main.post {
      if(id == streamRequestId && state != "idle") {
       cancel()
       failure(if (response?.code == 401 || response?.code == 403)
        "Veya could not refresh your session. Check your connection and try again."
        else "We couldn't process that recording. Please try again.")
      }
     }
    }
    override fun onClosing(socket: WebSocket, code: Int, reason: String) {
     socket.close(code, reason)
     main.post {
      if(id == streamRequestId && state == "generating") {
       streamSocket=null
       failure("The transcription stream closed before completing. Please try again.")
      }
     }
    }
    override fun onClosed(socket: WebSocket, code: Int, reason: String) {
     main.post {
      if(id == streamRequestId && state == "generating") {
       streamSocket=null
       failure("The transcription stream closed before completing. Please try again.")
      }
     }
    }
   })
   streamSocket=socket
  }
 }

 private fun pumpStreamAudio(id: Int, audio: AudioRecord, socket: WebSocket) {
  val chunk=ByteArray(3200) // 100 ms of mono linear16 at 16 kHz.
  while(state == "recording" && id == streamRequestId && streamRecorder === audio) {
   val count=audio.read(chunk,0,chunk.size)
   if (count < 0) {
    main.post {
     if (id == streamRequestId && state == "recording") {
      cancel(); failure("The microphone stopped. Please try recording again.")
     }
    }
    return
   }
   if(count == 0) continue
   var peak=0
   var index=0
   while(index + 1 < count) {
    val sample=((chunk[index].toInt() and 0xff) or (chunk[index + 1].toInt() shl 8))
    peak=max(peak, abs(sample.toShort().toInt())); index += 2
   }
   recordingAmplitude=peak
   if (peak >= VOICE_ACTIVITY_THRESHOLD) {
    heardSpeech=true
    lastSpeechAt=SystemClock.elapsedRealtime()
   }
   val encoded=android.util.Base64.encodeToString(chunk.copyOf(count), android.util.Base64.NO_WRAP)
   if(!socket.send(JSONObject().put("event", "audio").put("audio", encoded).toString())) break
  }
 }
 private fun recorderControls() {
  remove()
  val row=LinearLayout(this).apply {
   gravity=Gravity.CENTER_VERTICAL; setPadding(dp(8),dp(8),dp(8),dp(8)); background=recorderBackground(); elevation=dp(10).toFloat()
  }
  val lp=WindowManager.LayoutParams(dp(236),dp(68),WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
   WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,PixelFormat.TRANSLUCENT).apply { gravity=Gravity.TOP or Gravity.LEFT; x=this@FloatingAssistant.x; y=this@FloatingAssistant.y }
  val close=circle("×",Color.rgb(247,232,217),ink) { cancel(); bubble() }
  row.addView(close,LinearLayout.LayoutParams(dp(48),dp(48)))
  val capsule=Wave().apply { background=GradientDrawable().apply { setColor(ink); cornerRadius=dp(24).toFloat() }; setPadding(dp(8),0,dp(8),0) }
  row.addView(capsule,LinearLayout.LayoutParams(0,dp(48),1f).apply { setMargins(dp(10),0,dp(10),0) })
  row.addView(doneCircle(Color.rgb(255,157,27)) { finishRecording() },LinearLayout.LayoutParams(dp(48),dp(48)))
  panel=row; params=lp; wm.addView(row,lp); draggable(capsule)
 }
 private fun generatingControls() {
  remove()
  val row=LinearLayout(this).apply { gravity=Gravity.CENTER_VERTICAL; setPadding(dp(8),dp(8),dp(8),dp(8)); background=recorderBackground(); elevation=dp(10).toFloat() }
  val lp=WindowManager.LayoutParams(dp(236),dp(68),WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
   WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,PixelFormat.TRANSLUCENT).apply { gravity=Gravity.TOP or Gravity.LEFT; x=this@FloatingAssistant.x; y=this@FloatingAssistant.y }
  val close=circle("×",Color.rgb(247,232,217),ink) { cancel(); bubble() }
  row.addView(close,LinearLayout.LayoutParams(dp(48),dp(48)))
  val capsule=Wave().apply { background=GradientDrawable().apply { setColor(ink); cornerRadius=dp(24).toFloat() } }
  row.addView(capsule,LinearLayout.LayoutParams(0,dp(48),1f).apply { setMargins(dp(10),0,dp(10),0) })
  row.addView(Spinner(Color.rgb(255,157,27)),LinearLayout.LayoutParams(dp(48),dp(48)))
  panel=row; params=lp; wm.addView(row,lp)
 }
 private inner class Spinner(private val backgroundColor: Int) : View(this@FloatingAssistant) {
  private val fill=Paint(Paint.ANTI_ALIAS_FLAG).apply { color=backgroundColor }
  private val arc=Paint(Paint.ANTI_ALIAS_FLAG).apply { color=ink; style=Paint.Style.STROKE; strokeWidth=dp(3).toFloat(); strokeCap=Paint.Cap.ROUND }
  override fun onDraw(canvas: Canvas) {
   val center=width/2f; val radius=min(width,height)/2f
   canvas.drawCircle(center,height/2f,radius,fill)
   val inset=dp(12).toFloat(); val rect=RectF(inset,inset,width-inset,height-inset)
   canvas.drawArc(rect,(SystemClock.uptimeMillis()/4 % 360).toFloat(),245f,false,arc)
   if(state=="generating") postInvalidateDelayed(16)
  }
 }
 private inner class ModeBadge : View(this@FloatingAssistant) {
 var mode: String = "casual"
   set(value) { field=value; invalidate() }
  var active: Boolean = false
   set(value) { field=value; invalidate() }
  private val fill=Paint(Paint.ANTI_ALIAS_FLAG)
  private val line=Paint(Paint.ANTI_ALIAS_FLAG).apply { style=Paint.Style.STROKE; strokeWidth=dp(1).toFloat(); strokeCap=Paint.Cap.ROUND; strokeJoin=Paint.Join.ROUND }
  private val glyph=Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign=Paint.Align.CENTER; typeface=Typeface.DEFAULT_BOLD }
  override fun onDraw(canvas: Canvas) {
   fill.color=if(active) Color.rgb(255,157,27) else Color.rgb(255,249,240)
   line.color=ink
   glyph.color=ink
   val cx=width/2f; val cy=height/2f; canvas.drawCircle(cx,cy,min(width,height)/2f,fill)
   when(mode) {
    "casual" -> { canvas.drawCircle(cx,cy,dp(12).toFloat(),line); canvas.drawCircle(cx-dp(4),cy-dp(2),dp(1).toFloat(),Paint(line).apply { style=Paint.Style.FILL }); canvas.drawCircle(cx+dp(4),cy-dp(2),dp(1).toFloat(),Paint(line).apply { style=Paint.Style.FILL }); canvas.drawArc(RectF(cx-dp(6),cy-dp(1),cx+dp(6),cy+dp(8)),0f,180f,false,line) }
    "formal" -> { canvas.drawRoundRect(RectF(cx-dp(9),cy-dp(12),cx+dp(9),cy+dp(12)),dp(2).toFloat(),dp(2).toFloat(),line); canvas.drawLine(cx-dp(5),cy-dp(4),cx+dp(5),cy-dp(4),line); canvas.drawLine(cx-dp(5),cy+dp(2),cx+dp(5),cy+dp(2),line); canvas.drawLine(cx-dp(5),cy+dp(8),cx+dp(2),cy+dp(8),line) }
    else -> { glyph.textSize=dp(17).toFloat(); canvas.drawText(mode.take(1),cx,cy+dp(6),glyph) }
   }
  }
 }
 private fun arrowButton(direction: Int, action: () -> Unit) = object : View(this) {
  private val fill=Paint(Paint.ANTI_ALIAS_FLAG).apply { color=Color.argb(155,255,255,255) }
  private val arrow=Paint(Paint.ANTI_ALIAS_FLAG).apply { color=ink; style=Paint.Style.STROKE; strokeWidth=dp(2).toFloat(); strokeCap=Paint.Cap.ROUND; strokeJoin=Paint.Join.ROUND }
  init { setOnClickListener { haptic(); action() } }
  override fun onDraw(canvas: Canvas) {
   val cx=width/2f; val cy=height/2f; canvas.drawCircle(cx,cy,min(width,height)/2f,fill)
   val path=Path().apply { if(direction<0) { moveTo(cx+dp(4),cy-dp(7)); lineTo(cx-dp(4),cy); lineTo(cx+dp(4),cy+dp(7)) } else { moveTo(cx-dp(4),cy-dp(7)); lineTo(cx+dp(4),cy); lineTo(cx-dp(4),cy+dp(7)) } }
   canvas.drawPath(path,arrow)
  }
 }
 private inner class Wave: View(this@FloatingAssistant) {
  private val paint=Paint(Paint.ANTI_ALIAS_FLAG).apply { color=Color.rgb(255, 190, 78); strokeWidth=dp(3).toFloat(); strokeCap=Paint.Cap.ROUND }
  override fun onDraw(c: Canvas) {
   super.onDraw(c)
   // MediaRecorder reports a raw 16-bit peak. Ignore low room noise so the
   // waveform only moves in response to an actual nearby voice.
   val gated=(recordingAmplitude-900).coerceAtLeast(0).toFloat()/9000f
   val amp=sqrt(gated.coerceIn(0f, 1f))
   for(i in 0..8) {
    val variation=if(amp==0f) 0f else (.4f+.6f*abs(sin(i+SystemClock.uptimeMillis()/150.0))).toFloat()
    val h=(dp(3).toFloat()+amp*dp(15).toFloat()*variation).coerceAtMost(dp(17).toFloat())
    val xx=width*(i+1)/10f
    c.drawLine(xx,height/2f-h/2,xx,height/2f+h/2,paint)
   }
   if(state=="recording") postInvalidateDelayed(60)
  }
 }
 private fun finishRecording() {
 if(state!="recording") return
  main.removeCallbacks(amplitudeTicker); main.removeCallbacks(silenceWatcher)
  streamRecorder?.let { runCatching { it.stop() }; it.release() }; streamRecorder=null
  recordingAmplitude=0
  state="generating"
  generatingControls()
  streamSocket?.send(JSONObject().put("event", "finish").toString())
 }
 private fun processRecording(id:Int, file:File) {
  try {
   val endpoint=prefs.getString("endpoint", "")!!.trimEnd('/')
   val language=prefs.getString("language","en-IN")!!
   Log.i("VeyaAssistant","Processing request: endpoint=$endpoint selectedLanguage=$language")
   val result=postRecording("$endpoint/process",file,language)
   main.post { if(id==requestId) results(result) }
  } catch(e: Exception) {
   Log.e("VeyaAssistant","Recording processing failed",e)
   main.post {
    if(id==requestId) {
     val reason=e.message.orEmpty()
     failure(if (reason.contains("Veya Premium", ignoreCase = true) || reason.contains("subscription", ignoreCase = true)) reason
      else if (reason.contains("401") || reason.contains("403") || reason.contains("session has expired", ignoreCase = true))
       "Your Veya session needs to be refreshed. Open Veya and try again."
      else "We couldn't process that recording. Please try again.")
    }
   }
  } finally { file.delete(); if(recordingFile==file) recordingFile=null }
 }
 private fun improveFocusedText() {
  val root = applicationRoot()
  val node = root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
  val original = focusedText(node)
  if (root?.packageName?.toString() != targetPackage || original.isEmpty()) {
   Toast.makeText(this, "Tap a text field with text first.", Toast.LENGTH_SHORT).show(); refresh(); return
  }
  if (original.length > 6000) {
   Toast.makeText(this, "Please shorten the text to 6,000 characters or fewer.", Toast.LENGTH_LONG).show(); return
  }
  val source = prefs.getString("language", "en-IN") ?: "en-IN"
  val endpoint = prefs.getString("endpoint", "")!!.trimEnd('/')
  val id = ++requestId
  state = "generating"
  generatingControls()
  worker.execute {
   try {
    val result = postJson("$endpoint/translate", JSONObject().put("text", original).put("source_language", source))
    main.post { if (id == requestId) results(result, original) }
   } catch (error: Exception) {
    Log.e("VeyaAssistant", "Text processing failed", error)
    main.post {
     if (id == requestId) {
      val reason = error.message.orEmpty()
      failure(if (reason.contains("Premium", ignoreCase = true) || reason.contains("subscription", ignoreCase = true)) reason
       else "We couldn't process that text. Please try again.")
     }
    }
   }
  }
 }
 private fun postRecording(url:String, file:File, language:String):JSONObject {
  val requestBody=file.asRequestBody("audio/mp4".toMediaType())
  fun requestFor(token: String?) = Request.Builder()
   .url(url.removeSuffix("/process") + "/process-audio")
   .header("X-Veya-Source-Language", language)
   .apply { token?.takeIf { it.isNotBlank() }?.let { header("Authorization", "Bearer $it") } }
   .post(requestBody)
   .build()
  val started=SystemClock.elapsedRealtime()
  var response=httpClient.newCall(requestFor(activeFirebaseToken())).execute()
  if(response.code==401 || response.code==403) {
   response.close()
   response=httpClient.newCall(requestFor(activeFirebaseToken(forceRefresh=true))).execute()
  }
  response.use { response ->
   val raw=response.body?.string().orEmpty()
   val data=runCatching { JSONObject(raw) }.getOrElse { JSONObject() }
   Log.i("VeyaAssistant","OkHttp upload + processing: ${SystemClock.elapsedRealtime()-started}ms; protocol=${response.protocol}")
   if(!response.isSuccessful) error(data.optString("detail", "Translation service failed (${response.code})."))
   return data
  }
 }
 private fun activeFirebaseToken(forceRefresh: Boolean=false): String? {
  val now=SystemClock.elapsedRealtime()
  // Do not rely solely on the periodic job: Android can restart an
  // AccessibilityService after the app has been idle. The first recording in
  // that service instance refreshes its Firebase token silently.
  val refreshNow=forceRefresh || now-lastSuccessfulTokenRefreshAt >= TOKEN_FORCE_REFRESH_AFTER_MS
  val refreshed=runCatching {
   val user=FirebaseAuth.getInstance().currentUser ?: return@runCatching null
   Tasks.await(user.getIdToken(refreshNow),20,TimeUnit.SECONDS).token
  }.onFailure {
   Log.w("VeyaAssistant", "Firebase token request failed", it)
  }.getOrNull()
  if (!refreshed.isNullOrBlank()) {
   lastSuccessfulTokenRefreshAt=now
   return refreshed
  }
  // Only use the Flutter-to-service handoff before it could have expired.
  // It is never written to disk and is deliberately never reused on a forced
  // refresh after an authentication response from the gateway.
  val memoryToken=MainActivity.inMemoryFirebaseIdToken
  return memoryToken?.takeIf {
   !forceRefresh && now-MainActivity.inMemoryFirebaseTokenReceivedAt < TOKEN_FORCE_REFRESH_AFTER_MS
  }
 }

 /** Called from Flutter configuration and by the active accessibility service. */
 fun requestSilentTokenRefresh() {
  if (!tokenWorker.isShutdown) tokenWorker.execute { refreshFirebaseTokenSilently() }
 }

 private fun startTokenMaintenance() {
  tokenRefreshTask?.cancel(false)
  requestSilentTokenRefresh()
  tokenRefreshTask = tokenWorker.scheduleAtFixedRate(
   { refreshFirebaseTokenSilently() },
   TOKEN_REFRESH_INTERVAL_MINUTES,
   TOKEN_REFRESH_INTERVAL_MINUTES,
   TimeUnit.MINUTES,
  )
 }

 private fun refreshFirebaseTokenSilently() {
  if (!activeFirebaseToken(forceRefresh = true).isNullOrBlank()) {
   Log.d("VeyaAssistant", "Firebase ID token refreshed silently")
  }
 }
 private class RetryLater(val seconds: Long) : Exception()

 private fun postJson(url: String, body: JSONObject, opaque: Boolean = false): JSONObject {
  // Style text is safe JSON. The normal endpoint avoids edge WAF rejection of
  // opaque payloads before they reach the authenticated Cloud Run service.
  val payload = if (opaque) android.util.Base64.encodeToString(
   body.toString().toByteArray(Charsets.UTF_8),
   android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING,
  ) else body.toString()
  val mediaType = if (opaque) "application/octet-stream" else "application/json"
  fun requestFor(token: String?) = Request.Builder().url(url)
   .post(payload.toRequestBody(mediaType.toMediaType()))
   .apply { token?.takeIf { it.isNotBlank() }?.let { header("Authorization", "Bearer $it") } }
   .build()
  var response=httpClient.newCall(requestFor(activeFirebaseToken())).execute()
  if(response.code==401 || response.code==403) {
   response.close()
   response=httpClient.newCall(requestFor(activeFirebaseToken(forceRefresh=true))).execute()
  }
  response.use { response ->
   val raw = response.body?.string().orEmpty()
   if (!response.isSuccessful) {
    if (response.code == 429) {
     val seconds = response.header("Retry-After")?.toLongOrNull()?.coerceIn(1, 900) ?: 15L
     throw RetryLater(seconds)
    }
    val detail = runCatching { JSONObject(raw).optString("detail") }.getOrDefault("")
    error(detail.ifBlank { "Text request failed (${response.code})." })
   }
   return JSONObject(raw)
  }
 }
 private fun failure(message:String) { state="error"; show(280) { box ->
  val isPremium = message.contains("Premium", ignoreCase = true) || message.contains("subscription", ignoreCase = true)
  box.addView(text(message,14f).apply { if (isPremium) setTextColor(Color.WHITE) })
  if (isPremium) {
   box.addView(button("Open Veya") {
    prefs.edit().putBoolean("openPremiumRequested", true).apply()
    openingVeya = true
    remove()
    startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
   }.apply { setTextColor(mango) })
  } else {
   box.addView(button("Try again") { bubble() })
  }
  box.addView(button("Hide") { hidden=true; remove() }.apply { if (isPremium) setTextColor(Color.WHITE) })
 } }
 private fun languageLabels(code: String): Pair<String, String> = when (code) {
  "hi-IN" -> "Hindi" to "हिन्दी"
  "as-IN" -> "Assamese" to "অসমীয়া"
  "ml-IN" -> "Malayalam" to "മലയാളം"
  "ta-IN" -> "Tamil" to "தமிழ்"
  "te-IN" -> "Telugu" to "తెలుగు"
  "kn-IN" -> "Kannada" to "ಕನ್ನಡ"
  "bn-IN" -> "Bengali" to "বাংলা"
  "mr-IN" -> "Marathi" to "मराठी"
  "ne-IN" -> "Nepali" to "नेपाली"
  "gu-IN" -> "Gujarati" to "ગુજરાતી"
  "ur-IN" -> "Urdu" to "اردو"
  "pa-IN" -> "Punjabi" to "ਪੰਜਾਬੀ"
  else -> "English" to "English"
 }
 private fun results(data:JSONObject, replaceOriginal: String? = null) {
  state = "results"
  val styles = data.optJSONObject("styles") ?: JSONObject()
  val english = data.optString("english_text")
  val original = data.optString("original_text")
  val source = prefs.getString("language", "en-IN") ?: "en-IN"
  val pages = listOf(
   Triple("casual", "😎 Casual", styles.optString("casual", english)),
   Triple("professional", "👔 Professional", styles.optString("formal", english)),
   Triple("friendly", "😊 Friendly", ""), Triple("short", "✂️ Short", ""),
   Triple("empathetic", "🤗 Empathetic", ""), Triple("sarcastic", "🙃 Sarcastic", ""),
   Triple("gen-z", "🤙 Gen-Z", ""), Triple("angry", "😠 Angry", ""),
   Triple("rewrite", "✍️ Rewrite", ""), Triple("original", "🌐 ${languageLabels(source).second}", original),
  )
  var selected = 0
  fun rounded(fill: Int, radius: Int = 14, stroke: Int? = null) = GradientDrawable().apply {
   setColor(fill); cornerRadius = dp(radius).toFloat()
   stroke?.let { setStroke(dp(1), it) }
  }
  showResultSheet { box ->
   val header = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; orientation = LinearLayout.HORIZONTAL }
   fun action(label: String, description: String, click: () -> Unit) = TextView(this).apply {
    text = label; textSize = 17f; gravity = Gravity.CENTER; setTextColor(Color.WHITE)
    contentDescription = description; background = rounded(Color.rgb(42, 24, 60), 22)
    setOnClickListener { haptic(); click() }
   }
   header.addView(action("×", "Close results") { bubble() }, LinearLayout.LayoutParams(dp(42), dp(42)))
   val chips = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; orientation = LinearLayout.HORIZONTAL }
   val chipViews = mutableListOf<TextView>()
   val scroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(chips) }
   header.addView(scroll, LinearLayout.LayoutParams(0, dp(42), 1f).apply { leftMargin = dp(8); rightMargin = dp(8) })
   val microphone = object : View(this) {
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ink; style = Paint.Style.FILL }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
     color = ink; style = Paint.Style.STROKE; strokeWidth = dp(2).toFloat(); strokeCap = Paint.Cap.ROUND
    }
    override fun onDraw(canvas: Canvas) {
     val cx = width / 2f; val cy = height / 2f
     canvas.drawRoundRect(RectF(cx-dp(4), cy-dp(10), cx+dp(4), cy+dp(3)), dp(4).toFloat(), dp(4).toFloat(), fill)
     canvas.drawArc(RectF(cx-dp(8), cy-dp(5), cx+dp(8), cy+dp(10)), 0f, 180f, false, line)
     canvas.drawLine(cx, cy+dp(10), cx, cy+dp(13), line)
     canvas.drawLine(cx-dp(4), cy+dp(13), cx+dp(4), cy+dp(13), line)
    }
   }.apply {
    contentDescription = "Record again"; background = rounded(mango, 22)
    setOnClickListener { haptic(); state = "idle"; startRecording() }
   }
   header.addView(microphone, LinearLayout.LayoutParams(dp(42), dp(42)))
   box.addView(header, LinearLayout.LayoutParams(-1, dp(42)))

   val cache = mutableMapOf<String, String>()
   pages.filter { it.third.isNotBlank() }.forEach { cache[it.first] = it.third }
   val loading = mutableSetOf<String>()
   var retryAt = 0L
   val output = TextView(this).apply {
    textSize = 15f; setTextColor(Color.WHITE); setLineSpacing(dp(3).toFloat(), 1f)
    setPadding(dp(14), dp(14), dp(14), dp(14)); background = rounded(Color.rgb(39, 25, 54), 14)
   }
   val listScroll = ScrollView(this).apply { addView(output) }
   box.addView(listScroll, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(8) })
   val footer = LinearLayout(this).apply { gravity = Gravity.END or Gravity.CENTER_VERTICAL; orientation = LinearLayout.HORIZONTAL }
   val copy = action("Copy", "Copy selected text") {
    val value = cache[pages[selected].first] ?: return@action
    (getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager).setPrimaryClip(
     android.content.ClipData.newPlainText("Veya message", value))
    Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show()
   }.apply { textSize = 13f }
   val apply = action(if (replaceOriginal == null) "Insert" else "Replace", "Apply selected text") {
    cache[pages[selected].first]?.let { insert(it, replaceOriginal) }
   }.apply { textSize = 13f; setTypeface(null, Typeface.BOLD); setTextColor(ink); background = rounded(mango, 20) }
   footer.addView(copy, LinearLayout.LayoutParams(dp(70), dp(36)))
   footer.addView(apply, LinearLayout.LayoutParams(dp(80), dp(36)).apply { leftMargin = dp(8) })
   box.addView(footer, LinearLayout.LayoutParams(-1, dp(40)))
   fun updateOutput() {
    val value = cache[pages[selected].first]
    output.text = value ?: "Generating ${pages[selected].second.substringAfter(' ')}…"
    copy.isEnabled = value != null; apply.isEnabled = value != null
    copy.alpha = if (value != null) 1f else .4f; apply.alpha = if (value != null) 1f else .4f
    listScroll.scrollTo(0, 0)
   }
   fun select(index: Int) {
    selected = index
    chipViews.forEachIndexed { i, chip ->
     chip.setTextColor(if (i == index) ink else Color.WHITE)
     chip.background = rounded(if (i == index) mango else Color.rgb(42, 24, 60), 22)
    }
    val tone = pages[index].first
    updateOutput()
    if (cache.containsKey(tone)) return
    val remaining = ((retryAt - SystemClock.elapsedRealtime() + 999) / 1000).coerceAtLeast(0)
    if (remaining > 0) {
     output.text = "Veya is busy. Try this tone again in $remaining seconds. Your other results are still available."
     return
    }
    if (!loading.add(tone)) return
    val endpoint = prefs.getString("endpoint", "")!!.trimEnd('/')
    worker.execute {
     try {
      val body = JSONObject().put("original_text", original).put("english_text", english)
       .put("source_language", source).put("tone", tone)
      val value = postJson("$endpoint/styles-raw", body, opaque = true).getString("text")
      main.post {
       loading.remove(tone)
       if (panel === box && state == "results") {
        cache[tone] = value
        if (pages[selected].first == tone) updateOutput()
       }
      }
     } catch (error: Exception) {
      Log.w("VeyaAssistant", "Tone request failed: ${error.javaClass.simpleName}")
      main.post {
       loading.remove(tone)
       if (error is RetryLater) retryAt = SystemClock.elapsedRealtime() + error.seconds * 1000
       if (panel === box && state == "results" && pages[selected].first == tone) {
        output.text = if (error is RetryLater)
         "Veya is busy. Try this tone again in ${error.seconds} seconds. Your other results are still available."
        else "Couldn't generate this tone. Tap it to try again. Your other results are still available."
       }
      }
     }
    }
   }
   pages.forEachIndexed { index, item ->
    val chip = TextView(this).apply {
     text = item.second; textSize = 13f; gravity = Gravity.CENTER; setTypeface(null, Typeface.BOLD)
     setPadding(dp(14), 0, dp(14), 0); setOnClickListener { haptic(); select(index) }
    }
    chipViews.add(chip)
    chips.addView(chip, LinearLayout.LayoutParams(-2, dp(38)).apply { rightMargin = dp(6) })
   }
   select(0)
  }
 }
 private fun insert(value:String, replaceOriginal:String? = null) {
  val root=applicationRoot()
  val node=root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
  if(root?.packageName?.toString()!=targetPackage || node==null || !node.isEditable || node.isPassword) {
   Toast.makeText(this,"Tap the message field, then Insert again.",Toast.LENGTH_LONG).show(); return
  }
  val raw=node.text?.toString() ?: ""
  // Some messaging apps expose the visible "Message" hint as node text.
  // Treat an exact hint match as an empty composer rather than inserting after it.
  val hint=node.hintText?.toString()?.trim().orEmpty()
  val description=node.contentDescription?.toString()?.trim().orEmpty()
  val visible=raw.trim()
  val isComposerPlaceholder=listOf("message", "type a message", "write a message").any { visible.equals(it, ignoreCase=true) }
  val old=if(visible.isNotEmpty() && (visible==hint || visible==description || isComposerPlaceholder)) "" else raw
  if (replaceOriginal != null && old != replaceOriginal) {
   Toast.makeText(this,"The field changed. Open the editor again to update it.",Toast.LENGTH_LONG).show(); return
  }
  val a=node.textSelectionStart.coerceIn(0,old.length); val b=node.textSelectionEnd.coerceIn(a,old.length)
  val merged=if (replaceOriginal != null) value else old.substring(0,a)+value+old.substring(b)
  val ok=node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,merged) })
  if(ok) bubble() else Toast.makeText(this,"This field does not support Insert. Use Copy instead.",Toast.LENGTH_LONG).show()
 }
}
