package com.lege.mirror

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

class ControlAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: ControlAccessibilityService? = null
    }

    private val lock = Object()
    private var inFlight = false
    private var pendingPath: Path? = null
    private var pendingMs = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {}

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        if (instance === this) instance = null
        return super.onUnbind(intent)
    }

    fun gesture(path: Path, durationMs: Long): Boolean {
        var dispatchPath: Path? = null
        var dispatchMs = 0L
        synchronized(lock) {
            if (inFlight) {
                pendingPath = path
                pendingMs = durationMs
                return true
            }
            inFlight = true
            dispatchPath = path
            dispatchMs = durationMs
        }
        return dispatch(dispatchPath!!, dispatchMs)
    }

    private fun dispatch(path: Path, ms: Long): Boolean {
        return try {
            val stroke = GestureDescription.StrokeDescription(path, 0L, ms.coerceIn(16L, 5000L))
            val g = GestureDescription.Builder().addStroke(stroke).build()
            val ok = dispatchGesture(g, object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    next()
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    next()
                }
            }, null)
            if (!ok) {
                synchronized(lock) { inFlight = false }
            }
            ok
        } catch (e: Exception) {
            synchronized(lock) { inFlight = false }
            false
        }
    }

    private fun next() {
        var p: Path? = null
        var ms = 0L
        synchronized(lock) {
            inFlight = false
            val np = pendingPath
            if (np != null) {
                p = np
                ms = pendingMs
                pendingPath = null
                inFlight = true
            }
        }
        val path = p ?: return
        dispatch(path, ms)
    }

    fun global(which: Int): Boolean {
        return try {
            performGlobalAction(which)
        } catch (e: Exception) {
            false
        }
    }

    fun typeText(text: String): Boolean {
        return try {
            val root = rootInActiveWindow ?: return false
            var node = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (node == null) node = root.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY)
            if (node == null) return false
            val args = Bundle()
            args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        } catch (e: Exception) {
            false
        }
    }
}
