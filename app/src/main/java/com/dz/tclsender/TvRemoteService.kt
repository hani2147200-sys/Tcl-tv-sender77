package com.dz.tclsender

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

class TvRemoteService : AccessibilityService() {

    companion object {
        var instance: TvRemoteService? = null

        fun executeCommand(cmd: String) {
            val service = instance ?: return
            when (cmd) {
                "BACK" -> service.performGlobalAction(GLOBAL_ACTION_BACK)
                "HOME" -> service.performGlobalAction(GLOBAL_ACTION_HOME)
                "RECENTS" -> service.performGlobalAction(GLOBAL_ACTION_RECENTS)
                "UP" -> service.moveFocus(View.FOCUS_UP)
                "DOWN" -> service.moveFocus(View.FOCUS_DOWN)
                "LEFT" -> service.moveFocus(View.FOCUS_LEFT)
                "RIGHT" -> service.moveFocus(View.FOCUS_RIGHT)
                "OK" -> service.clickFocused()
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    private fun moveFocus(direction: Int) {
        val root = rootInActiveWindow ?: return
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: root.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY)
        val next = focused?.focusSearch(direction)
        if (next != null) {
            next.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            next.performAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS)
        }
    }

    private fun clickFocused() {
        val root = rootInActiveWindow ?: return
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: root.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY)
        if (focused != null) {
            focused.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }
    }

    fun performTap(x: Float, y: Float) {
        val root = rootInActiveWindow
        if (root != null) {
            val target = findBestClickableAt(root, x.toInt(), y.toInt())
            if (target != null) {
                target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                return
            }
        }
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 50))
            .build()
        dispatchGesture(gesture, null, null)
    }

    private fun findBestClickableAt(node: AccessibilityNodeInfo, x: Int, y: Int): AccessibilityNodeInfo? {
        val rect = Rect()
        node.getBoundsInScreen(rect)
        if (!rect.contains(x, y)) return null

        for (i in node.childCount - 1 downTo 0) {
            val child = node.getChild(i) ?: continue
            val found = findBestClickableAt(child, x, y)
            if (found != null) return found
        }

        if (node.isClickable || node.isFocusable) return node
        return null
    }
}
