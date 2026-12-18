package xiaojw.hook;

import android.content.Context;

import org.json.JSONArray;

/**
 * 承载 WxLoginHook 与 LoginHttpServer 之间共享的上下文数据和方法回调。
 * 用于解耦 LoginHttpServer，使其不再持有 WxLoginHook 实例引用。
 *
 * WxLoginHook 在初始化时创建此对象填充数据并注入回调，
 * LoginHttpServer 通过此对象读取数据、调用方法。
 */
public class ServerContext {

    // ========== SharedPreferences 常量 ==========

    public static final String SP_NAME = "wxcode_config";
    public static final String SP_KEY_VERSION_CONFIG = "version_config";
    public static final String SP_KEY_POWER_SAVER_MODE = "power_saver_mode";

    /** 最近一次启动时的监听端口，供后台/通知点击拼出本机配置页地址。 */
    public static volatile int lastKnownPort = 0;

    // ========== 静态常量 ==========

    public static final String COMMON_PACKAGE = "com.tencent.mm";
    public static final int MASTER_PORT = 8088;

    /** 插件版本号，与 app/build.gradle 的 versionName 保持一致。 */
    public static final String PLUGIN_VERSION = "2.2.0";

    /**
     * 默认 AppID，拆分为多个片段后运行时拼接，避免源码中出现明文。
     */
    private static final String[] DEFAULT_AUTO_APP_ID_PARTS = {
            "wxaa", "3a99", "9db5", "d744c6"
    };

    public static String getDefaultAutoAppId() {
        StringBuilder sb = new StringBuilder();
        for (String part : DEFAULT_AUTO_APP_ID_PARTS) {
            sb.append(part);
        }
        return sb.toString();
    }

    // ========== 实例数据字段 ==========

    /** 微信 Application 上下文，供配置更新检测读写 SharedPreferences / 发通知。 */
    public Context appContext;
    public String currentPackageName;
    public int currentUserId;
    public int httpPort;
    public String versionName;
    public String j1, c, a1, a7;
    public String j1StaticMethod, j1InstanceMethod;
    public String jsonString;

    /**
     * 配置版本号，每次 saveConfig/resetConfig 时递增。
     * LoginHttpServer 通过比对此值判断 HTML 缓存是否需要刷新。
     */
    public volatile long configGeneration = 0;

    // ========== 方法回调 ==========

    public Callback methods;

    /**
     * LoginHttpServer 需要调用的 WxLoginHook 方法集合。
     * WxLoginHook 在构建 ServerContext 时通过匿名类注入具体实现，
     * 从而保持自身方法的 private 可见性，无需对外暴露。
     */
    public interface Callback {
        void saveConfig(String configJson);
        String doLogin(String appId, ClassLoader classLoader);
        JSONArray getMemoryInstances();
        JSONArray fetchMasterInstances();
        void switchPowerMode(boolean powerSaver);
        void registerInstanceInMemory(String packageName, int userId, int port, String version);
        void resetConfig();
        String longestCommonPrefix(java.util.List<String> strs);
        String shortenClass(String s, String prefix);
        /** 应用已暂存的远端配置，返回结果 JSON。 */
        org.json.JSONObject applyRemoteConfig();
        /** 当前生效配置原文（用于与远端比对）。 */
        String currentConfigJson();
    }
}
