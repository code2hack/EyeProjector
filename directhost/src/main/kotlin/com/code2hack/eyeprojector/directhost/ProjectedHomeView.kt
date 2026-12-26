package com.code2hack.eyeprojector.directhost

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.widget.TextView
import com.code2hack.eyeprojector.directhost.apps.*
import java.io.Closeable
import kotlin.math.abs

/** One full-screen selection, shared by touch, the pad and Phone wheel input. */
class ProjectedHomeView @JvmOverloads constructor(
    context: Context,
    private val store: ChosenAppStore = ChosenApps.open(context),
    private val catalog: AppCatalog = InstalledAppCatalog(context.packageManager),
) : TextView(context) {
    private var entries = emptyList<ChosenAppEntry>()
    private var index = 0
    private val selected get() = entries.getOrNull(index)
    val selectedPackage get() = selected?.app?.packageName
    var onAppSelected: ((ChosenApp) -> Unit)? = null

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var contact: Pair<Float, Float>? = null
    private var scrollDistance = 0f
    private var subscription: Closeable? = null
    private val packageChanges = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) = refresh()
    }

    init {
        setBackgroundColor(Color.BLACK)
        setTextColor(Color.WHITE)
        gravity = Gravity.CENTER
        setTypeface(Typeface.DEFAULT, Typeface.BOLD)
        setOnClickListener {
            render()
            selected?.takeIf { it.availability == AppAvailability.AVAILABLE }?.let { onAppSelected?.invoke(it.app) }
        }
        refresh()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val side = minOf(w, h)
        if (side == 0) return
        val inset = side / 24
        setPadding(inset, inset, inset, inset)
        // Fit the complete label, including multiline and mixed-direction text, in the actual viewport.
        setAutoSizeTextTypeUniformWithConfiguration(1, maxOf(2, side / 3), 1, TypedValue.COMPLEX_UNIT_PX)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        subscription = ChosenApps.observe(context) { post { refresh() } }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_CHANGED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addDataScheme("package")
        }
        if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(packageChanges, filter, Context.RECEIVER_EXPORTED)
        else context.registerReceiver(packageChanges, filter)
        refresh()
    }

    override fun onDetachedFromWindow() {
        contact = null
        scrollDistance = 0f
        subscription?.close()
        subscription = null
        context.unregisterReceiver(packageChanges)
        super.onDetachedFromWindow()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE) refresh()
    }

    /** A new Home visit passes null. Catalog and selection changes keep the same package if present. */
    fun refresh(preferredPackage: String? = selectedPackage) {
        entries = store.projectedEntries(catalog)
        index = entries.indexOfFirst { it.app.packageName == preferredPackage }.coerceAtLeast(0)
        if (selectedPackage != preferredPackage) contact = null
        render()
    }

    private fun render() {
        val entry = selected
        isClickable = entry?.availability == AppAvailability.AVAILABLE
        text = when {
            entry == null -> context.getString(R.string.projected_home_empty)
            isClickable -> entry.app.label.ifBlank { entry.app.packageName }
            else -> context.getString(R.string.projected_home_missing, entry.app.label)
        }
    }

    fun showError(packageName: String, message: String) {
        if (selectedPackage == packageName && isClickable) text = message
    }

    private fun step(direction: Int) {
        contact = null
        scrollDistance = 0f
        if (entries.isEmpty()) return
        index = Math.floorMod(index + direction, entries.size)
        render()
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.actionMasked != MotionEvent.ACTION_SCROLL) return super.onGenericMotionEvent(event)
        val vertical = event.getAxisValue(MotionEvent.AXIS_VSCROLL)
        if (vertical == 0f) return super.onGenericMotionEvent(event)
        // The pad and HID each send one ±160 px event per step, including held repeats.
        // Android reports down as negative. Accumulate smaller head-motion deltas to one detent.
        contact = null
        scrollDistance -= vertical
        if (abs(vertical) >= 1f || abs(scrollDistance) >= 1f) step(if (vertical < 0f) 1 else -1)
        return true
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> contact = event.x to event.y
            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                val (x, y) = contact ?: return true
                val dx = abs(event.x - x)
                val dy = event.y - y
                if (dx > touchSlop || abs(dy) > touchSlop) {
                    contact = null
                    if (abs(dy) > dx) step(if (dy > 0) 1 else -1)
                } else if (event.actionMasked == MotionEvent.ACTION_UP) {
                    contact = null
                    if (isClickable) performClick()
                }
            }
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> contact = null
        }
        return true
    }
}
