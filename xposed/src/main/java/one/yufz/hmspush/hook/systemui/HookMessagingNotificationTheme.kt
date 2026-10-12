package one.yufz.hmspush.hook.systemui

import android.app.Notification
import android.content.Context
import android.service.notification.StatusBarNotification
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import one.yufz.hmspush.hook.XLog
import java.util.ArrayDeque

/** Use HyperOS's light foreground palette for folded and expanded glass conversation popups. */
class HookMessagingNotificationTheme {
    private var compatibilityFailureReported = false
    private var remainingBindingLogs = 12
    private var remainingExpandLogs = 6
    private val frameDiagnostics = MessagingThemeDiagnostics()

    fun hook(classLoader: ClassLoader) {
        // This is a HyperOS material workaround, not a global Android theme override.
        if (XposedHelpers.findClassIfExists(MATERIAL_CLASS, classLoader) == null) return
        val row = XposedHelpers.findClassIfExists(
            "com.android.systemui.statusbar.notification.row.ExpandableNotificationRow", classLoader,
        ) ?: return
        val content = XposedHelpers.findClassIfExists(
            "com.android.systemui.statusbar.notification.row.NotificationContentView", classLoader,
        ) ?: return
        for (method in arrayOf("setHeadsUpChild", "setExpandedChild")) {
            XposedBridge.hookAllMethods(content, method, guardedHook {
                val parent = XposedHelpers.getObjectField(it.thisObject, "mContainingNotification")
                    ?: return@guardedHook
                normalizePopup(parent)
            })
        }
        val bindings = XposedBridge.hookAllMethods(row, "onNotificationUpdated", guardedHook {
            normalizePopup(it.thisObject)
            observePopupFrame(it.thisObject)
        })
        XposedBridge.hookAllMethods(row, "setHeadsUp", guardedHook {
            if (it.args.firstOrNull() == true) normalizePopup(it.thisObject)
            observePopupFrame(it.thisObject)
        })

        // These callbacks run after RemoteViews re-apply and the wrapper's own binding,
        // including while an already-expanded conversation receives another message.
        var wrapperBindings = 0
        for (name in arrayOf(
            "NotificationConversationTemplateViewWrapper",
            "NotificationMessagingTemplateViewWrapper",
            "NotificationCompactHeadsUpTemplateViewWrapper",
        )) {
            val wrapper = XposedHelpers.findClassIfExists("$WRAPPER_PACKAGE.$name", classLoader) ?: continue
            wrapperBindings += XposedBridge.hookAllMethods(wrapper, "onContentUpdated", guardedHook {
                val parent = it.args.firstOrNull() ?: return@guardedHook
                normalizeWrapper(it.thisObject, parent)
                observePopupFrame(parent)
            }).size
        }

        // NotificationContentView calls this only when the shown wrapper changes.
        // This covers expansion/collapse without doing work on every animation frame.
        val wrapper = XposedHelpers.findClassIfExists("$WRAPPER_PACKAGE.NotificationViewWrapper", classLoader)
        val shown = wrapper?.let {
            XposedBridge.hookAllMethods(it, "onContentShown", guardedHook { param ->
                if (param.args.firstOrNull() != true) return@guardedHook
                val parent = XposedHelpers.getObjectField(param.thisObject, "mRow") ?: return@guardedHook
                normalizeWrapper(param.thisObject, parent)
                observePopupFrame(parent)
            }).size
        } ?: 0

        val header = XposedHelpers.findClassIfExists("$WRAPPER_PACKAGE.NotificationHeaderViewWrapper", classLoader)
        val expand = header?.let {
            XposedBridge.hookAllMethods(it, "updateExpandability", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (param.args.firstOrNull() != true) return
                    guarded { hideSingleMessageExpander(param) }
                }
            }).size
        } ?: 0
        XLog.d(TAG, "installed glass conversation hooks row=${bindings.size}" +
                " binding=$wrapperBindings shown=$shown expand=$expand")
    }

    private fun observePopupFrame(row: Any) {
        val view = row as? View ?: return
        val sbn = readNotification(row) ?: return
        if (!shouldNormalize(sbn) || !isPopup(row)) return
        frameDiagnostics.observe(view, {
            val current = readNotification(row)
            current != null && shouldNormalize(current) && isPopup(row)
        }, { shownPopupView(row) }, { shownVariant(row)?.name ?: "UNKNOWN" })
    }

    private fun guardedHook(callback: (XC_MethodHook.MethodHookParam) -> Unit): XC_MethodHook =
        object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                if (param.hasThrowable()) return
                guarded { callback(param) }
            }
        }

    private fun guarded(callback: () -> Unit) {
        try {
            callback()
        } catch (error: Throwable) {
            // Vendor internals are optional; a mismatch must not abort SystemUI binding.
            if (!compatibilityFailureReported) {
                compatibilityFailureReported = true
                XLog.e(TAG, "glass conversation compatibility unavailable", error)
            }
        }
    }

    private fun isInModal(row: Any): Boolean = runCatching {
            val injector = XposedHelpers.callMethod(row, "getInjector") ?: return@runCatching false
            XposedHelpers.getBooleanField(injector, "isInModal")
        }.getOrDefault(false)

    private fun isPopup(row: Any): Boolean =
        XposedHelpers.getBooleanField(row, "mIsHeadsUp") || isInModal(row)

    private fun contentVariant(wrapper: Any, row: Any): BridgedMessagingThemePolicy.ContentVariant? {
        val content = XposedHelpers.callMethod(row, "getPrivateLayout") ?: return null
        return when {
            wrapper === XposedHelpers.getObjectField(content, "mHeadsUpWrapper") -> BridgedMessagingThemePolicy.ContentVariant.HEADS_UP
            wrapper === XposedHelpers.getObjectField(content, "mExpandedWrapper") -> BridgedMessagingThemePolicy.ContentVariant.EXPANDED
            else -> null // Public/redacted and contracted shade wrappers keep their native palette.
        }
    }

    private fun shownWrapper(row: Any): Any? {
        val content = XposedHelpers.callMethod(row, "getPrivateLayout") ?: return null
        return XposedHelpers.getObjectField(content, "mShownWrapper")
    }

    private fun shownVariant(row: Any) = shownWrapper(row)?.let { contentVariant(it, row) }

    private fun shownPopupView(row: Any): View? {
        val wrapper = shownWrapper(row) ?: return null
        contentVariant(wrapper, row) ?: return null
        return XposedHelpers.getObjectField(wrapper, "mView") as? View
    }

    private fun normalizePopup(row: Any) {
        val content = XposedHelpers.callMethod(row, "getPrivateLayout") ?: return
        for (field in arrayOf("mHeadsUpWrapper", "mExpandedWrapper")) {
            val wrapper = XposedHelpers.getObjectField(content, field) ?: continue
            normalizeWrapper(wrapper, row)
        }
    }

    private fun normalizeWrapper(wrapper: Any, row: Any) {
        val sbn = readNotification(row) ?: return
        if (!shouldNormalize(sbn)) return
        val variant = contentVariant(wrapper, row) ?: return
        val headsUp = XposedHelpers.getBooleanField(row, "mIsHeadsUp")
        if (!BridgedMessagingThemePolicy.shouldNormalizeContent(variant, headsUp, isInModal(row))) return
        val layout = XposedHelpers.getObjectField(wrapper, "mView") as? View ?: return
        if (!BridgedMessagingThemePolicy.isMessagingLayout(layout.javaClass.name, layout.tag as? String)) return
        val palette = glassPalette(row) ?: return

        if (!BridgedMessagingThemePolicy.isCompactMessagingLayout(layout.javaClass.name, layout.tag as? String)) {
            val groups = XposedHelpers.callMethod(layout, "getMessagingGroups") as? List<*> ?: return
            // Layout setters retain the palette for the next bind; existing groups must
            // also be updated so their current message views and remote-input history agree.
            XposedHelpers.callMethod(layout, "setSenderTextColor", palette.primary)
            XposedHelpers.callMethod(layout, "setMessageTextColor", palette.secondary)
            for (group in groups.take(MAX_GROUPS)) {
                if (group != null) XposedHelpers.callMethod(group, "setTextColors", palette.primary, palette.secondary)
            }
        }
        // Header, compact body and time use separate TextViews outside the message groups.
        // Restrict writes to standard template IDs; never recolor custom controls or inputs.
        val pending = ArrayDeque<View>()
        pending.add(layout)
        var visited = 0
        while (pending.isNotEmpty() && visited++ < MAX_VIEWS) {
            val view = pending.removeFirst()
            val name = runCatching { view.resources.getResourceEntryName(view.id) }.getOrNull()
            if (name == "remote_input" || name == "smart_reply_container") continue
            if (view is TextView) {
                val color = when (BridgedMessagingThemePolicy.textRole(name)) {
                    BridgedMessagingThemePolicy.TextRole.PRIMARY -> palette.primary
                    BridgedMessagingThemePolicy.TextRole.SECONDARY -> palette.secondary
                    BridgedMessagingThemePolicy.TextRole.METADATA -> palette.metadata
                    BridgedMessagingThemePolicy.TextRole.ACTION -> palette.action
                    null -> null
                }
                if (color != null && view.currentTextColor != color) view.setTextColor(color)
            }
            if (view is ViewGroup) {
                for (index in 0 until minOf(view.childCount, MAX_VIEWS)) {
                    if (pending.size + visited >= MAX_VIEWS) break
                    pending.add(view.getChildAt(index))
                }
            }
        }
        if (remainingBindingLogs > 0) {
            remainingBindingLogs--
            XLog.d(TAG, "glass conversation id=${sbn.id} variant=$variant layout=${layout.javaClass.simpleName}" +
                    " primary=${hex(palette.primary)} body=${hex(palette.secondary)}" +
                    " metadata=${hex(palette.metadata)}")
        }
    }

    private fun hideSingleMessageExpander(param: XC_MethodHook.MethodHookParam) {
        val row = XposedHelpers.getObjectField(param.thisObject, "mRow") ?: return
        val sbn = readNotification(row) ?: return
        if (!shouldNormalize(sbn) || sbn.notification.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
        val layout = XposedHelpers.getObjectField(param.thisObject, "mView") as? View ?: return
        if (!BridgedMessagingThemePolicy.isMessagingLayout(layout.javaClass.name, layout.tag as? String)) return
        val extras = sbn.notification.extras ?: return
        val group = if (extras.containsKey(Notification.EXTRA_IS_GROUP_CONVERSATION)) {
            extras.getBoolean(Notification.EXTRA_IS_GROUP_CONVERSATION)
        } else null
        val count = extras.getParcelableArray(Notification.EXTRA_MESSAGES)?.size
        if (!BridgedMessagingThemePolicy.shouldHideExpandButton(group, count)) return

        // Let the native header hide its button and remove the hidden click target.
        // Do not mutate row/content expandability: gestures and full message data remain.
        // The next native call restores the button automatically when another message arrives.
        param.args[0] = false
        if (remainingExpandLogs > 0) {
            remainingExpandLogs--
            XLog.d(TAG, "hide single personal expander id=${sbn.id}")
        }
    }

    private fun glassPalette(row: Any): Palette? {
        val view = row as? View ?: return null
        val injector = XposedHelpers.callMethod(row, "getInjector") ?: return null
        val material = XposedHelpers.getObjectField(injector, "notificationMaterialStateInteractor") ?: return null
        val glass = XposedHelpers.callMethod(material, "isGlassMaterialType") as? Boolean ?: return null
        if (!glass) return null
        // Match the light foreground used for glass shade cards, even when the
        // device's global UI mode is light. Do not sample an already-wrong body color.
        val context = XposedHelpers.callStaticMethod(material.javaClass, "wrapDarkContext", view.context, true)
            as? Context ?: return null
        fun color(name: String): Int? {
            val id = context.resources.getIdentifier(name, "color", "com.android.systemui")
            return if (id == 0) null else context.getColor(id)
        }
        // Resolve the complete palette before any view is changed. No hardcoded fallback.
        return Palette(
            color("notification_primary_text_color_light") ?: return null,
            color("notification_secondary_text_color_light") ?: return null,
            color("notification_time_color") ?: return null,
            color("notification_action_text_color") ?: return null,
        )
    }

    private fun shouldNormalize(sbn: StatusBarNotification): Boolean {
        val notification = sbn.notification
        val operationPackage = XposedHelpers.callMethod(sbn, "getOpPkg") as? String
        return BridgedMessagingThemePolicy.shouldNormalize(
            operationPackage, sbn.packageName,
            notification.extras?.getString(Notification.EXTRA_TEMPLATE),
            notification.contentView != null || notification.bigContentView != null ||
                    notification.headsUpContentView != null,
            notification.color != Notification.COLOR_DEFAULT,
            notification.extras?.getBoolean("android.colorized", false) == true,
        )
    }

    private fun readNotification(row: Any): StatusBarNotification? {
        val adapterNotification = runCatching {
            val adapter = XposedHelpers.callMethod(row, "getEntryAdapter") ?: return@runCatching null
            XposedHelpers.callMethod(adapter, "getSbn")
        }.getOrNull() as? StatusBarNotification
        if (adapterNotification != null) return adapterNotification
        val entry = XposedHelpers.callMethod(row, "getEntry") ?: return null
        val getter = runCatching { XposedHelpers.callMethod(entry, "getSbn") }.getOrNull() as? StatusBarNotification
        return getter ?: XposedHelpers.getObjectField(entry, "mSbn") as? StatusBarNotification
    }

    private fun hex(color: Int): String = "0x${color.toUInt().toString(16)}"
    private data class Palette(val primary: Int, val secondary: Int, val metadata: Int, val action: Int)

    companion object {
        private const val TAG = "MessagingTheme"
        private const val MATERIAL_CLASS = "com.android.systemui.statusbar.notification.style.domain.NotificationMaterialStateInteractor"
        private const val WRAPPER_PACKAGE = "com.android.systemui.statusbar.notification.row.wrapper"
        private const val MAX_GROUPS = 25
        private const val MAX_VIEWS = 160
    }
}
