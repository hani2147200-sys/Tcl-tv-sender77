package com.dz.tclsender

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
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
                "UP" -> service.swipe(500f, 600f, 500f, 200f)
                "DOWN" -> service.swipe(500f, 200f, 500f, 600f)
                "LEFT" -> service.swipe(700f, 400f, 200f, 400f)
                "RIGHT" -> service.swipe(200f, 400f, 700f, 400f)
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

    private fun clickFocused() {
        val focused = rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY)
        if (focused != null) {
            focused.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        } else {
            val path = Path().apply { moveTo(640f, 360f) }
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, 50))
                .build()
            dispatchGesture(gesture, null, null)
        }
    }

        private fun swipe(x1: Float, y1: Float, x2: Float, y2: Float) {
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 120))
            .build()
        dispatchGesture(gesture, null, null)
    }

        fun performTap(x: Float, y: Float) {
        val root = rootInActiveWindow
        if (root != null) {
            val target = findNodeAt(root, x.toInt(), y.toInt())
            if (target != null) {
                var clickable: AccessibilityNodeInfo? = target
                while (clickable != null && !clickable.isClickable) {
                    clickable = clickable.parent
                }
                if (clickable != null) {
                    clickable.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                    clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    return
                }
            }
        }
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 50))
            .build()
        dispatchGesture(gesture, null, null)
    }

    private fun findNodeAt(node: AccessibilityNodeInfo, x: Int, y: Int): AccessibilityNodeInfo? {
        val rect = android.graphics.Rect()
        node.getBoundsInScreen(rect)
        if (!rect.contains(x, y)) return null
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findNodeAt(child, x, y)
            if (found != null) return found
        }
        return node
    }

    

}
