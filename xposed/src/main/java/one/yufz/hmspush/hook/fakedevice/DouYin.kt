package one.yufz.hmspush.hook.fakedevice

import android.os.Build
import de.robv.android.xposed.callbacks.XC_LoadPackage
import one.yufz.hmspush.hook.XLog
import one.yufz.xposed.findClass
import one.yufz.xposed.hookMethod
import org.json.JSONArray
import org.json.JSONObject


class DouYin : Common() {
    companion object {
        private const val TAG = "DouYin"

        // ByteDance push SDK helper. PushChannelHelper only treats the Xiaomi
        // channel (id 1) as available when this returns true, and the channel
        // list uploaded to /cloudpush/update_sender/ is derived from it.
        private const val CLASS_PUSH_TOOL_UTILS = "com.ss.android.message.util.ToolUtils"
        private const val CLASS_APP_LOG_NETWORK_CLIENT =
            "com.ss.android.ugc.aweme.statistic.AppLogNetworkClient"
        private const val CLASS_REQ_CONTEXT =
            "com.bytedance.common.utility.NetworkClient\$ReqContext"
    }

    // Douyin checks miui.os.Build in many unrelated places (widgets, permission
    // pages, badges). Forging that class switches all of them to MIUI-only
    // code paths, so only the push SDK's own MIUI gate is overridden here.
    override val fakeMiuiBuildClass: Boolean = false

    override fun fake(lpparam: XC_LoadPackage.LoadPackageParam): Boolean {
        super.fake(lpparam)
        if (Build.DISPLAY.contains("flyme", true) || Build.USER.contains("flyme", true)) {
            fakeProperty("ro.build.display.id" to "")
            fakeProperty("ro.build.user" to "")
            fakeProperty("ro.build.flyme.version" to "")
            fakeProperty("ro.flyme.version.id" to "")
        }

        hookPushChannelMiuiGate(lpparam.classLoader)
        hookUpdateSenderResponse(lpparam.classLoader)
        return true
    }

    private fun hookPushChannelMiuiGate(classLoader: ClassLoader) {
        try {
            classLoader.findClass(CLASS_PUSH_TOOL_UTILS).hookMethod("isMiui") {
                replace { true }
            }
            XLog.d(TAG, "hooked $CLASS_PUSH_TOOL_UTILS.isMiui")
        } catch (error: Throwable) {
            XLog.e(TAG, "push MIUI gate unavailable: ${error.message}", error)
        }
    }

    // Douyin (still in 41.x) posts update_sender through AppLogNetworkClient.
    // Keep the Xiaomi channel first in the server's allow_push_list. A missing
    // client class must not abort the MIUI gate hook above.
    private fun hookUpdateSenderResponse(classLoader: ClassLoader) {
        val classAppLogNetworkClient: Class<*>
        val classReqContext: Class<*>
        try {
            classAppLogNetworkClient = classLoader.findClass(CLASS_APP_LOG_NETWORK_CLIENT)
            classReqContext = classLoader.findClass(CLASS_REQ_CONTEXT)
        } catch (error: Throwable) {
            XLog.d(TAG, "update_sender client absent: ${error.message}")
            return
        }

        try {
            //public java.lang.String com.bytedance.common.network.DefaultNetWorkClient.post(java.lang.String,java.util.List,java.util.Map,com.bytedance.common.utility.NetworkClient$ReqContext)
            classAppLogNetworkClient.hookMethod(
                "post",
                String::class.java,
                List::class.java,
                Map::class.java,
                classReqContext,
            ) {
                doAfter {
                    val url = args[0] as String
                    if (!url.contains("/cloudpush/update_sender/")) return@doAfter

                    XLog.d(TAG, result.toString())

                    val json = result as String
                    val obj = JSONObject(json)
                    val allowPushList = obj.getJSONArray("allow_push_list")
                    val newArray = tryInsertMiPushChannel(allowPushList)
                    obj.put("allow_push_list", newArray)

                    result = obj.toString()

                    XLog.d(TAG, result.toString())
                }
            }
        } catch (error: Throwable) {
            XLog.e(TAG, "update_sender hook failed:${error.message}", error)
        }
    }

    private fun tryInsertMiPushChannel(originArray: JSONArray): JSONArray {
        val array = ArrayList<Int>()
        for (i in 0 until originArray.length()) {
            array.add(originArray.getInt(i))
        }
        array.remove(1)
        array.add(0, 1)
        return JSONArray(array)
    }
}
