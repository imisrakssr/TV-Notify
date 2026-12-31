package com.israk.tvnotify.tv

import android.animation.LayoutTransition
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.SoundPool
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.util.Base64
import android.util.LruCache
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.AccelerateInterpolator
import android.view.animation.LinearInterpolator
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.israk.tvnotify.R
import com.israk.tvnotify.common.Notif
import com.israk.tvnotify.common.Ui
import java.io.File

/**
 * Windows 11-style toast cards drawn in a small overlay window in one corner of the TV.
 *
 * Passive mode (default): the window never takes focus or touches, so the video underneath keeps playing and
 * keeps every remote key. Interactive mode: while a toast is on screen the window takes the D-pad:
 * OK opens the newest toast as a readable card, Back dismisses it; any other key closes the toasts.
 */
class Overlay(private val ctx: Context) {
    private val wm = ctx.getSystemService(WindowManager::class.java)
    private val h = Handler(Looper.getMainLooper())
    private var root: Root? = null
    private var params: WindowManager.LayoutParams? = null
    private var builtFor: String = ""
    /** key → card, oldest first */
    private val cards = LinkedHashMap<String, Card>()
    private var expanded: Card? = null

    private var pool: SoundPool? = null
    private var soundId = 0
    private var soundReady = false

    private class Look(
        val widthDp: Int, val titleSp: Float, val bodySp: Float, val avatarDp: Int,
        val bg: Int, val text: Int, val sub: Int, val stroke: Int, val accent: Int,
    )

    private inner class Card(val n: Notif, val view: LinearLayout, val title: TextView, val body: TextView,
                             val icon: ImageView, val progress: View) {
        val dismiss = Runnable { remove(n.key) }
    }

    private inner class Root : LinearLayout(ctx) {
        override fun dispatchKeyEvent(event: KeyEvent): Boolean = onKey(event) || super.dispatchKeyEvent(event)
    }

    private val atRight get() = TvPrefs.position.let { it == 0 || it == 2 }
    private val atTop get() = TvPrefs.position.let { it == 0 || it == 1 }

    private fun look(): Look {
        val alpha = (TvPrefs.opacity * 255 / 100) shl 24
        val light = TvPrefs.light
        val accent = if (light) 0xFF005FB8.toInt() else Ui.ACCENT
        return when (TvPrefs.size) {
            0 -> Look(290, 14f, 12.5f, 36, 0, 0, 0, 0, accent)
            2 -> Look(420, 18f, 15.5f, 52, 0, 0, 0, 0, accent)
            else -> Look(350, 15.5f, 13.5f, 44, 0, 0, 0, 0, accent)
        }.let {
            Look(it.widthDp, it.titleSp, it.bodySp, it.avatarDp,
                bg = alpha or (if (light) 0xF3F3F3 else 0x202328),
                text = if (light) 0xFF1B1B1B.toInt() else 0xFFFFFFFF.toInt(),
                sub = if (light) 0xFF5C6370.toInt() else 0xFFB8BEC7.toInt(),
                stroke = if (light) 0x1A000000 else 0x26FFFFFF,
                accent = accent)
        }
    }

    fun canDraw() = Settings.canDrawOverlays(ctx)

    // ---------------------------------------------------------------- show / remove

    /** [allowFocus]: false while the TV Notify settings screen is open, so a preview never steals the remote there. */
    fun show(n: Notif, allowFocus: Boolean) {
        if (!canDraw()) return
        val focus = TvPrefs.interactive && allowFocus
        val signature = "${TvPrefs.position}/${TvPrefs.size}/${TvPrefs.light}/${TvPrefs.opacityIdx}/$focus"
        if (root != null && signature != builtFor) clearNow()
        builtFor = signature
        val lk = look()

        cards[n.key]?.let { old ->
            // same notification updated (new message in the same chat, call ringing on): refresh in place
            removeNow(old)
        }
        val r = ensureWindow(lk, focus) ?: return
        removeBadge() // the toasts take the corner; the counter comes back when they are gone
        while (cards.size >= MAX_CARDS) cards.values.first().let { removeNow(it) }

        val card = build(n, lk)
        cards[n.key] = card
        val w = Ui.dp(ctx, lk.widthDp)
        r.addView(card.view, if (atTop) 0 else r.childCount, LinearLayout.LayoutParams(w, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = Ui.dp(ctx, 6); bottomMargin = Ui.dp(ctx, 6)
        })

        // slide in from the screen edge
        card.view.alpha = 0f
        card.view.translationX = (if (atRight) 1 else -1) * w * 0.55f
        card.view.animate().translationX(0f).alpha(1f).setDuration(340)
            .setInterpolator(DecelerateInterpolator(2.2f)).withLayer().start()

        val life = if (n.call) CALL_MS else TvPrefs.durationMs
        h.postDelayed(card.dismiss, life)
        card.progress.pivotX = 0f
        card.progress.animate().scaleX(0f).setDuration(life).setInterpolator(LinearInterpolator()).start()

        if (focus) r.post { r.requestFocus() }
        chime(n.call)
    }

    fun remove(key: String) {
        val card = cards.remove(key) ?: return
        h.removeCallbacks(card.dismiss)
        if (expanded === card) expanded = null
        card.progress.animate().cancel()
        card.view.animate().cancel()
        card.view.animate().translationX((if (atRight) 1 else -1) * card.view.width * 0.4f).alpha(0f)
            .setDuration(220).setInterpolator(AccelerateInterpolator(1.6f)).withLayer()
            .withEndAction {
                root?.removeView(card.view)
                if (cards.isEmpty()) detach()
            }.start()
    }

    fun clearAll() = cards.keys.toList().forEach { remove(it) }

    /** Drop everything at once (settings changed, service stopping). */
    fun clearNow() {
        cards.values.toList().forEach { h.removeCallbacks(it.dismiss) }
        cards.clear()
        expanded = null
        detach()
    }

    private fun removeNow(card: Card) {
        cards.remove(card.n.key)
        h.removeCallbacks(card.dismiss)
        card.view.animate().cancel()
        if (expanded === card) expanded = null
        root?.removeView(card.view)
    }

    /** An app icon arrived from the phone: show it on the cards that are up. */
    fun iconArrived(pkg: String) {
        val bmp = Icons.get(ctx, pkg) ?: return
        cards.values.filter { it.n.pkg == pkg }.forEach { it.icon.setImageBitmap(bmp); it.icon.background = null }
    }

    fun release() {
        clearNow()
        removeBadge()
        pool?.release()
        pool = null
        soundReady = false
    }

    // ---------------------------------------------------------------- window

    private fun ensureWindow(lk: Look, focus: Boolean): Root? {
        root?.let { return it }
        val margin = Ui.dp(ctx, 28)
        val r = Root().apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            // the edge side gets the margin (TV overscan); the other side room for the shadow
            val edge = margin
            val inset = Ui.dp(ctx, 16)
            setPadding(if (atRight) inset else edge, margin - Ui.dp(ctx, 6), if (atRight) edge else inset, margin - Ui.dp(ctx, 6))
            layoutTransition = LayoutTransition().apply {
                disableTransitionType(LayoutTransition.APPEARING)
                disableTransitionType(LayoutTransition.DISAPPEARING)
                setDuration(240)
            }
            isFocusable = focus
            isFocusableInTouchMode = focus
        }
        var flags = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
        if (!focus) flags = flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        val lp = WindowManager.LayoutParams(
            Ui.dp(ctx, lk.widthDp) + margin + Ui.dp(ctx, 16),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            flags,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = (if (atTop) Gravity.TOP else Gravity.BOTTOM) or (if (atRight) Gravity.RIGHT else Gravity.LEFT)
            x = 0
            y = 0
            title = "TV Notify"
        }
        return runCatching { wm.addView(r, lp); root = r; params = lp; r }.getOrNull()
    }

    private fun detach() {
        val r = root
        root = null
        params = null
        if (r != null) runCatching { wm.removeView(r) }
        updateBadge()
    }

    // ---------------------------------------------------------------- unread counter

    private var count = 0
    private var badge: View? = null
    private var badgeText: TextView? = null
    private var badgeFor = ""

    /** Number of notifications still in the phone's notification panel (0 hides the counter). */
    fun setCount(n: Int) {
        count = n.coerceAtLeast(0)
        updateBadge()
    }

    /** Shows the bell + number in the toast corner when there are no toasts, if enabled. */
    fun updateBadge() {
        val want = TvPrefs.counter && count > 0 && cards.isEmpty() && root == null && canDraw()
        if (!want) { removeBadge(); return }
        val label = if (count > 99) "99+" else count.toString()
        val signature = "${TvPrefs.position}/${TvPrefs.size}/${TvPrefs.light}/${TvPrefs.opacityIdx}"
        if (badge != null && signature == badgeFor) { badgeText?.text = label; return }
        removeBadge()
        badgeFor = signature
        val lk = look()
        val iconDp = when (TvPrefs.size) { 0 -> 16; 2 -> 24; else -> 20 }
        val v = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val ph = Ui.dp(ctx, iconDp * 0.6f)
            val pv = Ui.dp(ctx, iconDp * 0.4f)
            setPadding(ph, pv, ph, pv)
            // same look as the toasts (theme, opacity); in the light theme the pill uses the accent so white stays readable
            val bg = if (TvPrefs.light) (lk.accent and 0x00FFFFFF) or ((TvPrefs.opacity * 255 / 100) shl 24) else lk.bg
            background = GradientDrawable().apply {
                setColor(bg)
                cornerRadius = Ui.dp(ctx, 50).toFloat()
                setStroke(Ui.dp(ctx, 1), 0x26FFFFFF)
            }
            elevation = Ui.dp(ctx, 8).toFloat()
        }
        v.addView(ImageView(ctx).apply { setImageResource(R.drawable.ic_bell) }, LinearLayout.LayoutParams(Ui.dp(ctx, iconDp), Ui.dp(ctx, iconDp)))
        val t = Ui.text(ctx, label, lk.titleSp, 0xFFFFFFFF.toInt(), true)
        v.addView(t, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            leftMargin = Ui.dp(ctx, iconDp * 0.35f)
        })
        // a frame gives the shadow room inside the window
        val frame = android.widget.FrameLayout(ctx).apply {
            clipChildren = false
            clipToPadding = false
            val m = Ui.dp(ctx, 10)
            setPadding(m, m, m, m)
            addView(v)
        }
        val margin = Ui.dp(ctx, 28) - Ui.dp(ctx, 10)
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = (if (atTop) Gravity.TOP else Gravity.BOTTOM) or (if (atRight) Gravity.RIGHT else Gravity.LEFT)
            x = margin
            y = margin
            title = "TV Notify counter"
        }
        if (runCatching { wm.addView(frame, lp) }.isFailure) return
        badge = frame
        badgeText = t
        v.alpha = 0f
        v.scaleX = 0.8f
        v.scaleY = 0.8f
        v.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(260).setInterpolator(DecelerateInterpolator(2f)).start()
    }

    private fun removeBadge() {
        val b = badge ?: return
        badge = null
        badgeText = null
        runCatching { wm.removeView(b) }
    }

    // ---------------------------------------------------------------- remote keys (interactive mode)

    private fun onKey(e: KeyEvent): Boolean {
        when (e.keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_VOLUME_MUTE,
            KeyEvent.KEYCODE_POWER, KeyEvent.KEYCODE_HOME -> return false
        }
        if (e.action != KeyEvent.ACTION_UP) return true
        val newest = (if (cards.isEmpty()) null else cards.values.last()) ?: return false
        when (e.keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_BUTTON_A -> {
                val ex = expanded
                if (ex == null) expand(newest) else remove(ex.n.key)
            }
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> remove((expanded ?: newest).n.key)
            else -> clearAll()
        }
        return true
    }

    private fun expand(c: Card) {
        expanded = c
        h.removeCallbacks(c.dismiss)
        h.postDelayed(c.dismiss, EXPANDED_MS)
        c.progress.animate().cancel()
        c.progress.visibility = View.GONE
        c.title.maxLines = 4
        c.body.maxLines = 14
        c.body.textSize = c.body.textSize / ctx.resources.displayMetrics.scaledDensity * 1.12f
        (c.view.background as? GradientDrawable)?.setStroke(Ui.dp(ctx, 2), look().accent)
    }

    // ---------------------------------------------------------------- card view

    private fun build(n: Notif, lk: Look): Card {
        val pad = Ui.dp(ctx, 14)
        val radius = Ui.dp(ctx, 12).toFloat()
        val accent = if (n.call) Ui.GOOD else lk.accent

        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, Ui.dp(ctx, 11), pad, Ui.dp(ctx, 12))
            background = GradientDrawable().apply {
                setColor(lk.bg)
                cornerRadius = radius
                setStroke(Ui.dp(ctx, 1), if (n.call) (Ui.GOOD and 0x00FFFFFF) or 0x99000000.toInt() else lk.stroke)
            }
            elevation = Ui.dp(ctx, 10).toFloat()
        }

        // header: app icon · app name · time
        val header = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val iconSize = Ui.dp(ctx, 18)
        val icon = ImageView(ctx).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        val bmp = Icons.get(ctx, n.pkg)
        if (bmp != null) icon.setImageBitmap(bmp)
        else icon.background = Ui.round(accent, Ui.dp(ctx, 5).toFloat())
        header.addView(icon, LinearLayout.LayoutParams(iconSize, iconSize))
        val appName = (if (n.call) "Incoming call · " else "") + n.app
        header.addView(Ui.text(ctx, appName, lk.bodySp - 1.5f, if (n.call) Ui.GOOD else lk.sub, n.call).apply {
            maxLines = 1; ellipsize = TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = Ui.dp(ctx, 8) })
        header.addView(Ui.text(ctx, age(n.time), lk.bodySp - 2f, lk.sub))
        card.addView(header)

        // content: avatar + title + text
        val content = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val avatarBmp = n.avatar?.let { decode(it) }
        if (avatarBmp != null || n.call) {
            val s = Ui.dp(ctx, lk.avatarDp)
            val av: View = if (avatarBmp != null) ImageView(ctx).apply {
                setImageBitmap(avatarBmp)
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0x33FFFFFF) }
                outlineProvider = ViewOutlineProvider.BACKGROUND
                clipToOutline = true
            } else TextView(ctx).apply {
                text = n.title.trim().firstOrNull()?.uppercase() ?: "?"
                gravity = Gravity.CENTER
                setTextColor(0xFFFFFFFF.toInt())
                textSize = lk.titleSp + 2
                typeface = Typeface.DEFAULT_BOLD
                background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Ui.GOOD and 0x00FFFFFF or 0xCC000000.toInt()) }
            }
            content.addView(av, LinearLayout.LayoutParams(s, s).apply { rightMargin = Ui.dp(ctx, 12) })
        }
        val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val title = Ui.text(ctx, n.title.ifBlank { n.app }, lk.titleSp, lk.text, true).apply {
            // a title without a message is often the whole sentence ("Rahim reacted to your photo"): don't cut it
            maxLines = if (n.text.isBlank()) 3 else 1; ellipsize = TextUtils.TruncateAt.END
        }
        col.addView(title)
        val body = Ui.text(ctx, n.text, lk.bodySp, lk.sub).apply {
            maxLines = 2; ellipsize = TextUtils.TruncateAt.END
            setLineSpacing(0f, 1.12f)
            visibility = if (n.text.isBlank()) View.GONE else View.VISIBLE
        }
        col.addView(body, Ui.lp().apply { topMargin = Ui.dp(ctx, 4) })
        content.addView(col, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        card.addView(content, Ui.lp().apply { topMargin = Ui.dp(ctx, 10) })

        // time-left bar
        val progress = View(ctx).apply { background = Ui.round((accent and 0x00FFFFFF) or 0xAA000000.toInt(), Ui.dp(ctx, 2).toFloat()) }
        card.addView(progress, Ui.lp(h = Ui.dp(ctx, 3)).apply { topMargin = Ui.dp(ctx, 11) })

        return Card(n, card, title, body, icon, progress)
    }

    private fun age(t: Long): String {
        val m = (System.currentTimeMillis() - t) / 60000
        return if (m < 1) "now" else "${m}m ago"
    }

    private fun decode(b64: String): Bitmap? = runCatching {
        val bytes = Base64.decode(b64, Base64.DEFAULT)
        if (bytes.size > 120_000) null else BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    }.getOrNull()

    // ---------------------------------------------------------------- sound

    private fun chime(call: Boolean) {
        if (!TvPrefs.sound) return
        val p = pool
        if (p == null) {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            val np = SoundPool.Builder().setMaxStreams(1).setAudioAttributes(attrs).build()
            pool = np
            np.setOnLoadCompleteListener { sp, id, status ->
                if (status == 0) { soundReady = true; sp.play(id, VOL, VOL, 1, if (call) 1 else 0, 1f) }
            }
            soundId = np.load(ctx, R.raw.chime, 1)
            return
        }
        if (soundReady) p.play(soundId, VOL, VOL, 1, if (call) 1 else 0, 1f)
    }

    companion object {
        private const val MAX_CARDS = 3
        private const val CALL_MS = 45_000L
        private const val EXPANDED_MS = 60_000L
        private const val VOL = 0.7f
    }
}

/** App icons sent by the phone, cached on disk (by package) and in a small memory cache. */
object Icons {
    private val PKG = Regex("^[A-Za-z0-9_.]{1,150}$")
    private val cache = LruCache<String, Bitmap>(24)

    private fun file(ctx: Context, pkg: String) = File(File(ctx.filesDir, "icons").apply { mkdirs() }, "$pkg.png")

    fun has(ctx: Context, pkg: String) = PKG.matches(pkg) && file(ctx, pkg).exists()

    fun get(ctx: Context, pkg: String): Bitmap? {
        if (!PKG.matches(pkg)) return null
        cache.get(pkg)?.let { return it }
        val f = file(ctx, pkg)
        if (!f.exists()) return null
        return BitmapFactory.decodeFile(f.path)?.also { cache.put(pkg, it) }
    }

    fun save(ctx: Context, pkg: String, b64: String): Boolean {
        if (!PKG.matches(pkg)) return false
        val bytes = runCatching { Base64.decode(b64, Base64.DEFAULT) }.getOrNull() ?: return false
        if (bytes.isEmpty() || bytes.size > 200_000) return false
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return false
        file(ctx, pkg).writeBytes(bytes)
        cache.remove(pkg)
        return true
    }
}
