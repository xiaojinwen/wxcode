package xiaojw.hook;

import android.os.Build;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Iterator;
import java.util.Locale;

import de.robv.android.xposed.XposedBridge;
import fi.iki.elonen.NanoHTTPD;

/**
 * HTTP 服务，处理微信小程序的登录请求和配置管理。
 * 从 WxLoginHook 中抽离为独立 top-level 类，通过 ServerContext 与 WxLoginHook 通信。
 */
public class LoginHttpServer extends NanoHTTPD {

    private final ServerContext ctx;
    private final ClassLoader classLoader;

    // ========== 首页 HTML 缓存（配置变更时自动刷新） ==========

    /** 缓存的 HTML 模板（含 {SERVER_YEAR}/{SERVER_TIME} 占位符） */
    private volatile String cachedHtmlTemplate;
    /** 缓存对应的配置版本号 */
    private volatile long htmlCacheGeneration = -1;

    public LoginHttpServer(ServerContext ctx, int port, ClassLoader cl) {
        super(port);
        this.ctx = ctx;
        this.classLoader = cl;
    }

    /** 暴露 ServerContext，供 WxLoginHook 在配置变更时递增 configGeneration */
    public ServerContext getServerContext() {
        return ctx;
    }

    /**
     * 统一构建 JSON 错误响应，避免手动拼接导致注入和格式错误。
     */
    private static String buildJsonError(int errCode, String message) {
        try {
            return new JSONObject()
                    .put("err", errCode)
                    .put("msg", message != null ? message : "")
                    .toString();
        } catch (Exception e) {
            return "{\"err\":-500,\"msg\":\"internal error\"}";
        }
    }

    @Override
    public NanoHTTPD.Response serve(NanoHTTPD.IHTTPSession iHTTPSession) {
        if (!iHTTPSession.getMethod().equals(NanoHTTPD.Method.GET)) {
            return jsonResponse(Response.Status.NOT_FOUND, buildJsonError(-404, "接口不存在"));
        }

        String uri = iHTTPSession.getUri();

        // /whoami 接口：返回当前实例信息（JSON格式）
        if (uri.equals("/whoami")) {
            try {
                JSONObject info = new JSONObject();
                info.put("packageName", ctx.currentPackageName);
                info.put("userId", ctx.currentUserId);
                info.put("port", ctx.httpPort);
                info.put("version", ctx.versionName);
                info.put("j1", ctx.j1);
                info.put("c", ctx.c);
                info.put("a1", ServerContext.COMMON_PACKAGE + "." + ctx.a1);
                info.put("a7", ServerContext.COMMON_PACKAGE + "." + ctx.a7);
                info.put("j1StaticMethod", ctx.j1StaticMethod);
                info.put("j1InstanceMethod", ctx.j1InstanceMethod);
                return jsonResponse(Response.Status.OK, info.toString());
            } catch (Exception e) {
                return jsonResponse(Response.Status.INTERNAL_ERROR, buildJsonError(-500, e.getMessage()));
            }
        }

        // /register 接口：接收其他分身实例的注册通知，汇聚到内存实例表
        if (uri.equals("/register")) {
            try {
                String portStr = iHTTPSession.getParms().get("port");
                String userIdStr = iHTTPSession.getParms().get("userId");
                String ver = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N
                        ? iHTTPSession.getParms().getOrDefault("version", "")
                        : null;
                String pkg = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N
                        ? iHTTPSession.getParms().getOrDefault("packageName", "com.tencent.mm")
                        : null;
                if (portStr != null && userIdStr != null) {
                    ctx.methods.registerInstanceInMemory(pkg, Integer.parseInt(userIdStr), Integer.parseInt(portStr), ver);
                    JSONObject r = new JSONObject();
                    r.put("success", true);
                    r.put("registeredPort", portStr);
                    return jsonResponse(Response.Status.OK, r.toString());
                }
                return jsonResponse(Response.Status.BAD_REQUEST, buildJsonError(-1, "missing port/userId"));
            } catch (Exception e) {
                return jsonResponse(Response.Status.INTERNAL_ERROR, buildJsonError(-500, e.getMessage()));
            }
        }

        // /instances 接口：返回所有已启动的实例（主端口汇总内存表 / 其他实例向主端口拉取）
        if (uri.equals("/instances")) {
            try {
                JSONArray instances;
                if (ctx.httpPort == ServerContext.MASTER_PORT) {
                    instances = ctx.methods.getMemoryInstances();
                } else {
                    JSONArray master = ctx.methods.fetchMasterInstances();
                    instances = master != null ? master : ctx.methods.getMemoryInstances();
                }

                JSONObject portMap = new JSONObject();
                for (int i = 0; i < instances.length(); i++) {
                    JSONObject item = instances.getJSONObject(i);
                    String key = item.getString("packageName") + "_User" + item.getInt("userId");
                    portMap.put(key, item.getInt("port"));
                }

                JSONObject result = new JSONObject();
                result.put("instances", instances);
                result.put("portMap", portMap);
                result.put("current", ctx.currentPackageName);
                result.put("currentUserId", ctx.currentUserId);
                result.put("currentPort", ctx.httpPort);
                result.put("count", instances.length());
                result.put("role", ctx.httpPort == ServerContext.MASTER_PORT ? "master" : "slave");
                return jsonResponse(Response.Status.OK, result.toString());
            } catch (Exception e) {
                return jsonResponse(Response.Status.INTERNAL_ERROR, buildJsonError(-500, e.getMessage()));
            }
        }

        // /config 接口：查看/切换保活模式
        if (uri.equals("/config")) {
            String mode = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N
                    ? iHTTPSession.getParms().getOrDefault("mode", "")
                    : "";
            if ("performance".equals(mode) || "power_saver".equals(mode)) {
                ctx.methods.switchPowerMode("power_saver".equals(mode));
            }
            try {
                JSONObject cfg = new JSONObject();
                cfg.put("mode", KeepAliveService.powerSaverMode ? "power_saver" : "performance");
                cfg.put("modeDesc", KeepAliveService.powerSaverMode ? "省电模式(AlarmManager定时唤醒)" : "性能模式(常驻WakeLock)");
                return jsonResponse(Response.Status.OK, cfg.toString());
            } catch (Exception e) {
                return jsonResponse(Response.Status.INTERNAL_ERROR, buildJsonError(-500, e.getMessage()));
            }
        }

        // /config_raw 接口：返回格式化后的版本配置 JSON 文本（供在线编辑使用）
        if (uri.equals("/config_raw")) {
            try {
                String prettyJson = new JSONObject(ctx.jsonString).toString(2);
                return NanoHTTPD.newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", prettyJson);
            } catch (Exception e) {
                return NanoHTTPD.newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", ctx.jsonString);
            }
        }

        // /save_config 接口：新增或更新版本配置（持久化保存，类似保活模式的保存方式）
        if (uri.equals("/save_config")) {
            try {
                String action = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N
                        ? iHTTPSession.getParms().getOrDefault("action", "")
                        : "";
                if ("save".equals(action)) {
                    String configStr = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N
                            ? iHTTPSession.getParms().getOrDefault("config", "")
                            : "";
                    if (configStr != null && !configStr.isEmpty()) {
                        ctx.methods.saveConfig(configStr);
                        JSONObject r = new JSONObject();
                        r.put("success", true);
                        r.put("msg", "配置已保存，重启微信后生效");
                        return jsonResponse(Response.Status.OK, r.toString());
                    }
                    return jsonResponse(Response.Status.BAD_REQUEST, buildJsonError(-1, "缺少config参数"));
                } else if ("add_version".equals(action)) {
                    String version = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N
                            ? iHTTPSession.getParms().getOrDefault("version", "") : "";
                    String j1Val = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N
                            ? iHTTPSession.getParms().getOrDefault("j1", "") : "";
                    String cVal = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N
                            ? iHTTPSession.getParms().getOrDefault("c", "") : "";
                    String a1Val = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N
                            ? iHTTPSession.getParms().getOrDefault("a1", "") : "";
                    String a7Val = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N
                            ? iHTTPSession.getParms().getOrDefault("a7", "") : "";
                    String j1Static = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N
                            ? iHTTPSession.getParms().getOrDefault("j1_static_method", "") : "";
                    String j1Instance = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N
                            ? iHTTPSession.getParms().getOrDefault("j1_instance_method", "") : "";
                    if (version != null && !version.isEmpty() && j1Val != null && !j1Val.isEmpty() && cVal != null && !cVal.isEmpty()) {
                        JSONObject rootCfg = new JSONObject(ctx.jsonString);
                        JSONObject verObj = new JSONObject();
                        verObj.put("j1", j1Val);
                        verObj.put("c", cVal);
                        if (a1Val != null && !a1Val.isEmpty()) verObj.put("a1", a1Val);
                        if (a7Val != null && !a7Val.isEmpty()) verObj.put("a7", a7Val);
                        if (j1Static != null && !j1Static.isEmpty()) verObj.put("j1_static_method", j1Static);
                        if (j1Instance != null && !j1Instance.isEmpty()) verObj.put("j1_instance_method", j1Instance);
                        rootCfg.put(version, verObj);
                        ctx.methods.saveConfig(rootCfg.toString());
                        JSONObject r = new JSONObject();
                        r.put("success", true);
                        r.put("msg", "版本 " + version + " 配置已" + (rootCfg.has(version) ? "更新" : "新增") + "，重启微信后生效");
                        return jsonResponse(Response.Status.OK, r.toString());
                    }
                    return jsonResponse(Response.Status.BAD_REQUEST, buildJsonError(-1, "缺少必要参数(version/j1/c)"));
                } else if ("delete_version".equals(action)) {
                    String version = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N
                            ? iHTTPSession.getParms().getOrDefault("version", "") : "";
                    if (version != null && !version.isEmpty()) {
                        JSONObject rootCfg = new JSONObject(ctx.jsonString);
                        if (rootCfg.has(version)) {
                            rootCfg.remove(version);
                            ctx.methods.saveConfig(rootCfg.toString());
                            JSONObject r = new JSONObject();
                            r.put("success", true);
                            r.put("msg", "版本 " + version + " 配置已删除，重启微信后生效");
                            return jsonResponse(Response.Status.OK, r.toString());
                        }
                        return jsonResponse(Response.Status.BAD_REQUEST, buildJsonError(-1, "版本 " + version + " 不存在"));
                    }
                    return jsonResponse(Response.Status.BAD_REQUEST, buildJsonError(-1, "缺少version参数"));
                } else if ("reset".equals(action)) {
                    ctx.methods.resetConfig();
                    JSONObject r = new JSONObject();
                    r.put("success", true);
                    r.put("msg", "配置已重置为默认值（重启生效）");
                    return jsonResponse(Response.Status.OK, r.toString());
                }
                return jsonResponse(Response.Status.BAD_REQUEST, buildJsonError(-1, "未知操作"));
            } catch (Exception e) {
                return jsonResponse(Response.Status.INTERNAL_ERROR, buildJsonError(-500, e.getMessage()));
            }
        }

        // /login 接口：执行登录（后台唤醒逻辑已由 doLogin 内部按需处理）
        if (uri.equals("/login")) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                return jsonResponse(Response.Status.OK,
                        ctx.methods.doLogin(iHTTPSession.getParms().getOrDefault("appId", ServerContext.getDefaultAutoAppId()), classLoader));
            }
        }

        // ========== 配置更新检测相关接口 ==========

        // 这些接口都要读写 SharedPreferences / 发通知，缺少 Context 时直接给出可读错误
        boolean isUpdateApi = uri.equals("/check_update") || uri.equals("/update_state")
                || uri.equals("/apply_update") || uri.equals("/dismiss_update")
                || uri.equals("/update_settings") || uri.equals("/do_update") || uri.equals("/prompt_seen") || uri.equals("/test_notify");
        if (isUpdateApi && ctx.appContext == null) {
            return jsonResponse(Response.Status.INTERNAL_ERROR,
                    buildJsonError(-500, "配置更新功能未初始化（Context 为空），请重启微信后重试"));
        }

        // /check_update 接口：主动拉取远端完整配置并返回差异。
        // auto=1 表示由后台自动检测调用（发现更新会发一次系统通知，同一内容不重复）；
        // 省略或 auto=0 表示配置页手动检测，不弹通知。
        if (uri.equals("/check_update")) {
            try {
                String autoStr = param(iHTTPSession, "auto");
                boolean auto = "1".equals(autoStr) || "true".equalsIgnoreCase(autoStr);
                JSONObject r = ConfigUpdater.check(ctx.appContext, ctx.methods.currentConfigJson(), !auto);
                return jsonResponse(Response.Status.OK, r.toString());
            } catch (Throwable t) {
                return jsonResponse(Response.Status.INTERNAL_ERROR, buildJsonError(-500, t.getMessage()));
            }
        }

        // /update_state 接口：读取上次检测结果（不发网络请求），配置页打开时调用
        if (uri.equals("/update_state")) {
            try {
                return jsonResponse(Response.Status.OK,
                        ConfigUpdater.state(ctx.appContext, ctx.methods.currentConfigJson()).toString());
            } catch (Throwable t) {
                return jsonResponse(Response.Status.INTERNAL_ERROR, buildJsonError(-500, t.getMessage()));
            }
        }

        // /do_update 接口：无需 JavaScript 的直达入口。
        // 浏览器地址栏访问 /do_update 即自动检测并写入远端配置，返回可读结果页，
        // 用于页面按钮被浏览器广告过滤拦截时作为兜底。
        if (uri.equals("/do_update")) {
            try {
                String current = ctx.methods.currentConfigJson();
                JSONObject chk = ConfigUpdater.check(ctx.appContext, current, true);
                if (!chk.optBoolean("success", false)) {
                    return htmlResponse(buildSimpleResultPage("更新失败", "检测失败：" + chk.optString("error", "未知错误"), false));
                }
                if (!chk.optBoolean("hasUpdate", false)) {
                    return htmlResponse(buildSimpleResultPage("已是最新", "当前配置与远端一致，无需写入。", true));
                }
                JSONObject applied = ctx.methods.applyRemoteConfig();
                if (applied.optBoolean("success", false)) {
                    int added = chk.optJSONArray("added") != null ? chk.optJSONArray("added").length() : 0;
                    int updated = chk.optJSONArray("updated") != null ? chk.optJSONArray("updated").length() : 0;
                    return htmlResponse(buildSimpleResultPage("更新完成",
                            "已写入远端配置：新增 " + added + " 个版本，变更 " + updated + " 个版本。请重启微信使配置生效。", true));
                }
                return htmlResponse(buildSimpleResultPage("更新失败",
                        applied.optString("error", "写入失败"), false));
            } catch (Throwable t) {
                return htmlResponse(buildSimpleResultPage("更新失败", String.valueOf(t.getMessage()), false));
            }
        }

        // /apply_update 接口：把已暂存的远端配置写入并持久化
        if (uri.equals("/apply_update")) {
            try {
                if (!ConfigUpdater.hasPending(ctx.appContext)) {
                    return jsonResponse(Response.Status.BAD_REQUEST, buildJsonError(-1, "没有待应用的配置，请先检测更新"));
                }
                return jsonResponse(Response.Status.OK, ctx.methods.applyRemoteConfig().toString());
            } catch (Throwable t) {
                return jsonResponse(Response.Status.INTERNAL_ERROR, buildJsonError(-500, t.getMessage()));
            }
        }

        // /test_notify 接口：发一条测试系统通知，验证通知权限/渠道是否可用
        if (uri.equals("/test_notify")) {
            try {
                boolean ok = ConfigUpdater.postTestNotification(ctx.appContext);
                JSONObject r = new JSONObject();
                r.put("success", ok);
                r.put("msg", ok ? "测试通知已发送，请下拉通知栏查看" : "发送失败：请检查微信通知权限");
                return jsonResponse(Response.Status.OK, r.toString());
            } catch (Throwable t) {
                return jsonResponse(Response.Status.INTERNAL_ERROR, buildJsonError(-500, t.getMessage()));
            }
        }

        // /prompt_seen 接口：记录网页确认框已经主动弹过某份远端内容（同一内容只弹一次）
        if (uri.equals("/prompt_seen")) {
            try {
                ConfigUpdater.markPrompted(ctx.appContext, param(iHTTPSession, "digest"));
                JSONObject r = new JSONObject();
                r.put("success", true);
                return jsonResponse(Response.Status.OK, r.toString());
            } catch (Throwable t) {
                return jsonResponse(Response.Status.INTERNAL_ERROR, buildJsonError(-500, t.getMessage()));
            }
        }

        // /dismiss_update 接口：忽略本次提醒，之后同一份内容不再弹通知
        if (uri.equals("/dismiss_update")) {
            try {
                ConfigUpdater.dismiss(ctx.appContext);
                JSONObject r = new JSONObject();
                r.put("success", true);
                r.put("msg", "已忽略本次提醒，该版本内容不再通知");
                return jsonResponse(Response.Status.OK, r.toString());
            } catch (Throwable t) {
                return jsonResponse(Response.Status.INTERNAL_ERROR, buildJsonError(-500, t.getMessage()));
            }
        }

        // /update_settings 接口：自动检测开关、检测间隔、自定义代理
        if (uri.equals("/update_settings")) {
            try {
                Boolean auto = null;
                String autoStr = param(iHTTPSession, "auto");
                if (!autoStr.isEmpty()) {
                    auto = "1".equals(autoStr) || "true".equalsIgnoreCase(autoStr) || "on".equalsIgnoreCase(autoStr);
                }
                Integer interval = null;
                String intervalStr = param(iHTTPSession, "interval");
                if (!intervalStr.isEmpty()) {
                    try {
                        interval = Integer.parseInt(intervalStr.trim());
                    } catch (NumberFormatException ignored) {
                    }
                }
                String proxy = iHTTPSession.getParms().containsKey("proxy")
                        ? param(iHTTPSession, "proxy") : null;
                ConfigUpdater.saveSettings(ctx.appContext, auto, interval, proxy);
                JSONObject r = ConfigUpdater.state(ctx.appContext, ctx.methods.currentConfigJson());
                r.put("msg", "设置已保存");
                return jsonResponse(Response.Status.OK, r.toString());
            } catch (Throwable t) {
                return jsonResponse(Response.Status.INTERNAL_ERROR, buildJsonError(-500, t.getMessage()));
            }
        }

        // 首页HTML页面 — 使用缓存，仅在配置变更时重建
        return htmlResponse(getCachedHomePage());
    }

    /** 生成纯 HTML 的操作结果页（不依赖脚本），用于 /do_update 等直达入口。 */
    private static String buildSimpleResultPage(String title, String message, boolean ok) {
        StringBuilder h = new StringBuilder();
        h.append("<!DOCTYPE html><html lang='zh-CN'><head><meta charset='UTF-8'>");
        h.append("<meta name='viewport' content='width=device-width, initial-scale=1.0'>");
        h.append("<title>wxcode 配置更新</title>");
        h.append("<style>body{font-family:sans-serif;padding:24px;background:#f5f7fa;color:#2c3e50}");
        h.append("h1{font-size:1.4em;border-bottom:3px solid #3498db;padding-bottom:8px}");
        h.append("p{background:#fff;padding:14px;border-radius:8px;border-left:4px solid ");
        h.append(ok ? "#27ae60" : "#e74c3c");
        h.append(";line-height:1.7}a{color:#3498db}</style></head><body>");
        h.append("<h1>").append(ok ? "✅ " : "⚠️ ").append(title).append("</h1>");
        h.append("<p>").append(message).append("</p>");
        h.append("<p><a href='/'>← 返回配置页</a></p>");
        h.append("</body></html>");
        return h.toString();
    }

    /** 安全读取查询参数（API 24 以下没有 Map.getOrDefault）。 */
    private static String param(NanoHTTPD.IHTTPSession session, String key) {
        String v = session.getParms().get(key);
        return v == null ? "" : v;
    }

    // ========== 便捷响应方法 ==========

    private static NanoHTTPD.Response jsonResponse(Response.Status status, String json) {
        return NanoHTTPD.newFixedLengthResponse(status, "application/json", json);
    }

    private static NanoHTTPD.Response htmlResponse(String html) {
        NanoHTTPD.Response response =
                NanoHTTPD.newFixedLengthResponse(Response.Status.OK, NanoHTTPD.MIME_HTML, html);
        // 页面自带更新检测面板，必须每次都拿最新脚本：禁止浏览器缓存，
        // 否则升级插件后容易看到旧页面（按钮缺失、逻辑过时）。
        response.addHeader("Cache-Control", "no-store, no-cache, must-revalidate");
        response.addHeader("Pragma", "no-cache");
        response.addHeader("Expires", "0");
        return response;
    }

    /**
     * 获取缓存的首页 HTML。比对 ctx.configGeneration 判断是否需要重建。
     * 多个线程可能同时进入并重建，但这是无害的（最终一致），且配置变更极其低频。
     */
    private String getCachedHomePage() {
        long currentGen = ctx.configGeneration;
        String cached = cachedHtmlTemplate;
        if (cached != null && htmlCacheGeneration == currentGen) {
            // 缓存有效，仅替换动态占位符
            return cached.replace("{SERVER_YEAR}", getCurrentYear())
                    .replace("{SERVER_TIME}", getCurrentTimeString());
        }
        // 重建缓存（配置已变更或首次访问）
        try {
            JSONObject config = new JSONObject(ctx.jsonString);
            cachedHtmlTemplate = buildHomePageHtml(config);
            htmlCacheGeneration = currentGen;
            XposedBridge.log("xiaojw-wxcode" + " 首页HTML缓存已刷新 gen=" + currentGen);
            return cachedHtmlTemplate.replace("{SERVER_YEAR}", getCurrentYear())
                    .replace("{SERVER_TIME}", getCurrentTimeString());
        } catch (Exception e) {
            XposedBridge.log("xiaojw-wxcode" + " 首页HTML构建失败: " + e.getMessage());
            return "<html><body><h1>服务器内部错误</h1></body></html>";
        }
    }

    /** 获取当前年份（版权用） */
    private static String getCurrentYear() {
        return new SimpleDateFormat("yyyy", Locale.getDefault()).format(new Date());
    }

    /** 获取当前时间字符串（服务器时间展示用） */
    private static String getCurrentTimeString() {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(new Date());
    }

    /**
     * 构建首页 HTML（仅在配置变更或首次访问时调用）。
     * 使用 {SERVER_TIME} 占位符代替动态时间，每次请求时替换。
     */
    private String buildHomePageHtml(JSONObject jSONObject) throws Exception {
        StringBuilder sb = new StringBuilder(8000);
        sb.append("<!DOCTYPE html>");
        sb.append("<html lang='zh-CN'>");
        sb.append("<head>");
        sb.append("<meta charset='UTF-8'>");
        sb.append("<meta name='viewport' content='width=device-width, initial-scale=1.0'>");
        sb.append("<title>wxcode版本信息</title>");
        sb.append("<style>");
        sb.append("body {");
        sb.append("  font-family: 'Segoe UI', Tahoma, Geneva, Verdana, sans-serif;");
        sb.append("  line-height: 1.6;");
        sb.append("  margin: 0;");
        sb.append("  padding: 20px;");
        sb.append("  background: linear-gradient(135deg, #f5f7fa 0%, #c3cfe2 100%);");
        sb.append("  min-height: 100vh;");
        sb.append("}");
        sb.append(".container {");
        sb.append("  max-width: 1000px;");
        sb.append("  margin: 0 auto;");
        sb.append("  background-color: white;");
        sb.append("  border-radius: 15px;");
        sb.append("  box-shadow: 0 10px 30px rgba(0, 0, 0, 0.1);");
        sb.append("  padding: 30px;");
        sb.append("}");
        sb.append("h1 {");
        sb.append("  color: #2c3e50;");
        sb.append("  text-align: center;");
        sb.append("  margin-bottom: 30px;");
        sb.append("  font-size: 2.5em;");
        sb.append("  border-bottom: 3px solid #3498db;");
        sb.append("  padding-bottom: 10px;");
        sb.append("}");
        sb.append("h2 {");
        sb.append("  color: #34495e;");
        sb.append("  margin-top: 30px;");
        sb.append("  margin-bottom: 15px;");
        sb.append("  font-size: 1.5em;");
        sb.append("  display: flex;");
        sb.append("  align-items: center;");
        sb.append("}");
        sb.append("h2:before {");
        sb.append("  content: '';");
        sb.append("  width: 4px;");
        sb.append("  height: 24px;");
        sb.append("  background: #3498db;");
        sb.append("  margin-right: 10px;");
        sb.append("  border-radius: 2px;");
        sb.append("}");
        sb.append("p {");
        sb.append("  background: #f8f9fa;");
        sb.append("  padding: 12px 15px;");
        sb.append("  border-radius: 8px;");
        sb.append("  margin: 10px 0;");
        sb.append("  border-left: 4px solid #3498db;");
        sb.append("}");
        sb.append("a {");
        sb.append("  color: #3498db;");
        sb.append("  text-decoration: none;");
        sb.append("  font-weight: bold;");
        sb.append("  transition: all 0.3s ease;");
        sb.append("}");
        sb.append("a:hover {");
        sb.append("  color: #2980b9;");
        sb.append("  text-decoration: underline;");
        sb.append("}");
        sb.append("table {");
        sb.append("  width: 100%;");
        sb.append("  border-collapse: collapse;");
        sb.append("  margin-top: 20px;");
        sb.append("  box-shadow: 0 5px 15px rgba(0, 0, 0, 0.05);");
        sb.append("  border-radius: 10px;");
        sb.append("  overflow: hidden;");
        sb.append("}");
        sb.append(".version-scroll {");
        sb.append("  overflow-x: auto;");
        sb.append("  border-radius: 10px;");
        sb.append("}");
        sb.append(".version-scroll table th:first-child,");
        sb.append(".version-scroll table td:first-child {");
        sb.append("  position: sticky;");
        sb.append("  left: 0;");
        sb.append("  z-index: 1;");
        sb.append("  box-shadow: 2px 0 0 rgba(0, 0, 0, 0.08);");
        sb.append("}");
        sb.append(".version-scroll table th:first-child {");
        sb.append("  background: linear-gradient(to right, #3498db, #2c3e50);");
        sb.append("}");
        sb.append(".version-scroll table td:first-child {");
        sb.append("  background: #ffffff;");
        sb.append("}");
        sb.append(".version-scroll table tr:nth-child(even) td:first-child {");
        sb.append("  background: #f8f9fa;");
        sb.append("}");
        sb.append("th {");
        sb.append("  background: linear-gradient(to right, #3498db, #2c3e50);");
        sb.append("  color: white;");
        sb.append("  padding: 15px;");
        sb.append("  text-align: left;");
        sb.append("  font-weight: 600;");
        sb.append("  letter-spacing: 0.5px;");
        sb.append("}");
        sb.append("td {");
        sb.append("  padding: 12px 15px;");
        sb.append("  border-bottom: 1px solid #eee;");
        sb.append("}");
        sb.append("tr:nth-child(even) {");
        sb.append("  background-color: #f8f9fa;");
        sb.append("}");
        sb.append("tr:hover {");
        sb.append("  background-color: #e8f4fc;");
        sb.append("  transition: background-color 0.2s ease;");
        sb.append("}");
        sb.append(".version {");
        sb.append("  font-weight: bold;");
        sb.append("  color: #2c3e50;");
        sb.append("}");
        sb.append(".code {");
        sb.append("  font-family: 'Courier New', monospace;");
        sb.append("  background: #f1f1f1;");
        sb.append("  padding: 3px 6px;");
        sb.append("  border-radius: 4px;");
        sb.append("  color: #e74c3c;");
        sb.append("}");
        sb.append(".footer {");
        sb.append("  text-align: center;");
        sb.append("  margin-top: 30px;");
        sb.append("  color: #7f8c8d;");
        sb.append("  font-size: 0.9em;");
        sb.append("}");
        sb.append(".instance-list {");
        sb.append("  margin-top: 15px;");
        sb.append("}");
        sb.append(".instance-item {");
        sb.append("  background: #f8f9fa;");
        sb.append("  padding: 10px 15px;");
        sb.append("  border-radius: 8px;");
        sb.append("  margin: 8px 0;");
        sb.append("  border-left: 4px solid #3498db;");
        sb.append("  display: flex;");
        sb.append("  justify-content: space-between;");
        sb.append("  align-items: center;");
        sb.append("}");
        sb.append(".instance-item.current {");
        sb.append("  border-left-color: #27ae60;");
        sb.append("  background: #e8f8f5;");
        sb.append("}");
        sb.append(".instance-item .port {");
        sb.append("  font-weight: bold;");
        sb.append("  color: #3498db;");
        sb.append("  font-size: 1.2em;");
        sb.append("}");
        sb.append(".instance-item.current .port {");
        sb.append("  color: #27ae60;");
        sb.append("}");
        sb.append("</style>");
        sb.append("</head>");
        sb.append("<body>");
        sb.append("<div class='container'>");
        sb.append("<h1>📦 wxcode </h1>");

        // 动态实例列表区域（通过 JavaScript 加载）
        sb.append("<h2>📋 所有已启动实例</h2>");
        sb.append("<div id='instance-list' class='instance-list'>");
        sb.append("<p style='color:#666;'>正在加载实例列表...</p>");
        sb.append("</div>");
        sb.append("<script>");
        sb.append("fetch('/instances').then(r => r.json()).then(data => {");
        sb.append("  const list = document.getElementById('instance-list');");
        sb.append("  if (data.count === 0) {");
        sb.append("    list.innerHTML = '<p style=\"color:#e74c3c;\">⚠️ 实例列表为空，可能原因：</p><ul><li>微信刚启动，实例尚未注册</li><li>主端口(8088)未启动，分身实例无法上报</li></ul><p>请刷新页面重试，或检查日志。</p>';");
        sb.append("    return;");
        sb.append("  }");
        sb.append("  let html = '<p>共检测到 <strong>' + data.count + '</strong> 个已启动的微信实例：</p>';");
        sb.append("  data.instances.forEach(inst => {");
        sb.append("    const isCurrent = inst.packageName === data.current && inst.userId === data.currentUserId;");
        sb.append("    html += '<div class=\"instance-item' + (isCurrent ? ' current' : '') + '\">';");
        sb.append("    html += '<span><code>' + inst.packageName + '</code> (User ' + inst.userId + ') | 版本 ' + inst.version + '</span>';");
        sb.append("    html += '<span class=\"port\">端口 ' + inst.port + '</span>';");
        sb.append("    html += '</div>';");
        sb.append("  });");
        sb.append("  list.innerHTML = html;");
        sb.append("}).catch(e => {");
        sb.append("  document.getElementById('instance-list').innerHTML = '<p style=\"color:#e74c3c;\">❌ 加载失败: ' + e + '</p><p>请检查 HTTP 服务是否正常运行。</p>';");
        sb.append("});");
        sb.append("</script>");

        sb.append("<h2>📦 当前实例信息</h2>");
        sb.append("<p><strong>包名：</strong> <code>").append(ctx.currentPackageName).append("</code></p>");
        sb.append("<p><strong>User ID：</strong> <code>").append(String.valueOf(ctx.currentUserId)).append("</code> <small style='color:#666;'>（用于区分系统级分身）</small></p>");
        sb.append("<p><strong>HTTP端口：</strong> <code>").append(String.valueOf(ctx.httpPort)).append("</code></p>");
        sb.append("<p><strong>微信版本：</strong> <code>").append(ctx.versionName).append("</code></p>");

        sb.append("<h2>📖 API接口说明</h2>");
        sb.append("<table>");
        sb.append("<thead><tr><th>接口</th><th>说明</th><th>示例</th></tr></thead>");
        sb.append("<tbody>");
        sb.append("<tr><td><code>/whoami</code></td><td>返回当前实例信息(JSON)</td><td><a href='/whoami'>点击查看</a></td></tr>");
        sb.append("<tr><td><code>/instances</code></td><td>返回端口映射表(JSON)</td><td><a href='/instances'>点击查看</a></td></tr>");
        sb.append("<tr><td><code>/login</code></td><td>执行登录获取code</td><td><a href='/login?appId=" + ServerContext.getDefaultAutoAppId() + "'>点击测试</a></td></tr>");
        sb.append("</tbody></table>");

        sb.append("<h2>⚡ 保活模式切换</h2>");
        sb.append("<p>当前模式：<strong id='currentMode'>加载中...</strong></p>");
        sb.append("<div style='display:flex;gap:12px;flex-wrap:wrap;margin-bottom:16px'>");
        sb.append("<button onclick='switchMode(\"performance\")' style='padding:10px 20px;font-size:14px;cursor:pointer;background:#4CAF50;color:#fff;border:none;border-radius:6px'>⚡ 性能模式（即时响应，耗电3-9%/天）</button>");
        sb.append("<button onclick='switchMode(\"power_saver\")' style='padding:10px 20px;font-size:14px;cursor:pointer;background:#2196F3;color:#fff;border:none;border-radius:6px'>🔋 省电模式（定时唤醒，耗电0.1%/天，响应延迟2-9分钟）</button>");
        sb.append("</div>");
        sb.append("<div style='background:#fff8e1;border-left:4px solid #ff9800;padding:12px 15px;border-radius:8px;margin:12px 0;font-size:0.92em;color:#5d4037'>");
        sb.append("<strong>⚠️ 重要提示：</strong><br>");
        sb.append("<strong>性能模式</strong>需在系统设置中将微信设为<strong>“后台无限制/允许后台活动”</strong>才能即时响应，否则系统仍会限制网络，导致请求卡顿。<br>");
        sb.append("<span style='color:#666;font-size:0.9em'>设置路径参考：</span><br>");
        sb.append("<span style='color:#666;font-size:0.9em'>• MIUI/澎湃OS：设置 → 应用设置 → 微信 → 省电策略 → 无限制（并开启自启动）</span><br>");
        sb.append("<span style='color:#666;font-size:0.9em'>• HarmonyOS/EMUI：设置 → 应用 → 微信 → 耗电详情 → 启动管理 → 关闭自动管理，全部手动允许</span><br>");
        sb.append("<span style='color:#666;font-size:0.9em'>• ColorOS/OriginOS：设置 → 电池 → 微信 → 后台保持运行/允许后台活动（并开启自启动）</span><br>");
        sb.append("<span style='display:block;margin-top:6px'><strong>省电模式</strong>通过 AlarmManager 定时唤醒，对后台限制更鲁棒，但响应有 2-9 分钟延迟。</span>");
        sb.append("</div>");
        sb.append("<script>");
        sb.append("fetch('/config').then(r=>r.json()).then(d=>{document.getElementById('currentMode').textContent=d.modeDesc;});");
        sb.append("function switchMode(m){fetch('/config?mode='+m).then(r=>r.json()).then(d=>{alert('已切换：'+d.modeDesc);location.reload();});}");
        sb.append("</script>");

        sb.append("<h2>💡 分身端口映射</h2>");
        sb.append("<p>端口计算公式：<code>基础端口(8088) + User ID偏移</code></p>");
        sb.append("<p><code>User ID &gt; 100 时: 8200 + (User ID % 100)</code></p>");
        sb.append("<table>");
        sb.append("<thead><tr><th>类型</th><th>标识</th><th>端口</th></tr></thead>");
        sb.append("<tbody>");
        sb.append("<tr><td>主用户微信</td><td><code>com.tencent.mm (User 0)</code></td><td>8088</td></tr>");
        sb.append("<tr><td>系统分身(OPPO/vivo等)</td><td><code>com.tencent.mm (User 10)</code></td><td>8098</td></tr>");
        sb.append("<tr><td>系统分身(小米等)</td><td><code>com.tencent.mm (User 999)</code></td><td>8299</td></tr>");
        sb.append("</tbody></table>");
        sb.append("<p>💡 提示：系统分身包名均为 <code>com.tencent.mm</code>。所有分身启动后向主端口(用户0的<code>8088</code>)发送注册通知，由主端口汇总所有端口；访问任意实例的 <a href='/instances'>/instances</a> 即可看到全部（主端口<code>role=master</code>，其余<code>slave</code>）。跨用户共享依赖<code>127.0.0.1</code>互通（多数系统分身满足）。</p>");

        // 显示公共配置
        JSONObject commonConfig = jSONObject.optJSONObject("common");
        if (commonConfig != null) {
            sb.append("<h2>⚙️ 公共配置</h2>");
            sb.append("<table>");
            sb.append("<thead><tr><th>配置项</th><th>值</th></tr></thead>");
            sb.append("<tbody>");
            sb.append("<tr><td><code>j1_static_method</code></td><td class='code'>").append(commonConfig.optString("j1_static_method", "-")).append("</td></tr>");
            sb.append("<tr><td><code>j1_instance_method</code></td><td class='code'>").append(commonConfig.optString("j1_instance_method", "-")).append("</td></tr>");
            sb.append("<tr><td><code>COMMON_PACKAGE</code></td><td class='code'>").append(ServerContext.COMMON_PACKAGE).append("</td></tr>");
            sb.append("</tbody></table>");
            sb.append("<p style='color:#666;font-size:0.9em;'>💡 公共配置为所有版本提供默认值，版本配置可覆盖公共配置</p>");
        }

        sb.append("<h2>📋 适配版本列表</h2>");
        sb.append("<div class='version-scroll'>");
        sb.append("<table>");
        sb.append("<thead>");
        sb.append("<tr>");
        sb.append("<th>版本号</th>");
        sb.append("<th>j1 参数</th>");
        sb.append("<th>c 参数</th>");
        sb.append("<th>a1 (h2→1参)</th>");
        sb.append("<th>a7 (l2→2参)</th>");
        sb.append("<th>覆盖配置</th>");
        sb.append("</tr>");
        sb.append("</thead>");
        // 计算所有 a1/a7 的公共前缀，展示时省略只保留尾部不同的类名段
        java.util.List<String> classNames = new java.util.ArrayList<>();
        Iterator<String> preIt = jSONObject.keys();
        while (preIt.hasNext()) {
            String key = preIt.next();
            if ("common".equals(key)) continue;
            JSONObject o = jSONObject.getJSONObject(key);
            String a = o.optString("a1", "");
            String b = o.optString("a7", "");
            if (a.contains(".")) classNames.add(a);
            if (b.contains(".")) classNames.add(b);
        }
        final String aPrefix = ctx.methods.longestCommonPrefix(classNames);
        sb.append("<tbody>");
        Iterator<String> itKeys = jSONObject.keys();
        while (itKeys.hasNext()) {
            String next = itKeys.next();
            if ("common".equals(next)) continue;
            JSONObject jSONObject2 = jSONObject.getJSONObject(next);
            String string = jSONObject2.getString("j1");
            String string2 = jSONObject2.getString("c");
            String a1Full = jSONObject2.optString("a1", "-");
            String a7Full = jSONObject2.optString("a7", "-");
            String stringA1 = ctx.methods.shortenClass(a1Full, aPrefix);
            String stringA7 = ctx.methods.shortenClass(a7Full, aPrefix);

            // 检查覆盖的配置
            StringBuilder overrideConfig = new StringBuilder();
            if (jSONObject2.has("j1_static_method")) {
                overrideConfig.append("j1_static_method=").append(jSONObject2.getString("j1_static_method"));
            }
            if (jSONObject2.has("j1_instance_method")) {
                if (overrideConfig.length() > 0) overrideConfig.append("<br>");
                overrideConfig.append("j1_instance_method=").append(jSONObject2.getString("j1_instance_method"));
            }
            String overrideDisplay = overrideConfig.length() > 0 ? overrideConfig.toString() : "<span style='color:#999'>-</span>";

            sb.append("<tr>");
            sb.append("<td class='version'>").append(next).append("</td>");
            sb.append("<td class='code'>").append(string).append("</td>");
            sb.append("<td class='code'>").append(string2).append("</td>");
            sb.append("<td class='code' title='").append(a1Full).append("'>").append(stringA1).append("</td>");
            sb.append("<td class='code' title='").append(a7Full).append("'>").append(stringA7).append("</td>");
            sb.append("<td class='code'>").append(overrideDisplay).append("</td>");
            sb.append("</tr>");
        }
        sb.append("</tbody>");
        sb.append("</table>");
        sb.append("</div>");

        sb.append("<h2>⚙️ 版本配置管理</h2>");
        appendUpdateSection(sb);
        sb.append("<div style='background:#fff3e0;border-left:4px solid #ff9800;padding:12px 15px;border-radius:8px;margin:12px 0;font-size:0.92em;color:#5d4037'>");
        sb.append("<strong>💡 说明：</strong><br>");
        sb.append("您可以在此新增/修改微信版本的适配配置，保存后将持久化保存，类似保活模式的保存方式。<br>");
        sb.append("每次保存会覆盖整个配置，新增版本前请先复制下方现有配置到文本框修改再保存。<br>");
        sb.append("修改保存后<b>需重启微信</b>新配置才会生效。");
        sb.append("</div>");
        sb.append("<div style='background:#e8f4fd;border-left:4px solid #2196F3;padding:10px 15px;border-radius:8px;margin:12px 0;font-size:0.92em;color:#1565c0'>");
        sb.append("<strong>💡 操作无响应？</strong> 点击上方按钮后如果浏览器一直无响应，请切换到微信前台再切回来（唤醒后台进程），然后重试即可。");
        sb.append("</div>");
        sb.append("<div style='background:#f0f4ff;border-left:4px solid #7c4dff;padding:12px 15px;border-radius:8px;margin:12px 0;font-size:0.92em;color:#4a148c'>");
        sb.append("<strong>🤖 Hook 配置自动生成工具</strong><br>");
        sb.append("不知道新版微信的 j1/c/a1/a7 参数？试试这个自动分析工具：");
        sb.append("<a href='https://github.com/xiaojinwen/wxcode-hook-config' target='_blank' style='display:inline-block;margin-top:6px;padding:6px 14px;background:#7c4dff;color:#fff;text-decoration:none;border-radius:6px;font-weight:bold'>🔗 前往 wxcode-hook-config →</a>");
        sb.append("</div>");
        sb.append("<h3>📝 编辑完整配置（JSON 格式）</h3>");
        sb.append("<textarea id='configEditor' style='width:100%;height:250px;font-family:monospace;font-size:13px;padding:10px;border:1px solid #ddd;border-radius:8px;box-sizing:border-box' readonly></textarea>");
        sb.append("<div style='display:flex;gap:8px;margin-top:8px;flex-wrap:wrap'>");
        sb.append("<button onclick='loadConfigToEditor()' style='padding:8px 16px;font-size:13px;cursor:pointer;background:#3498db;color:#fff;border:none;border-radius:6px'>📖 加载当前配置</button>");
        sb.append("<button onclick='saveFullConfig()' style='padding:8px 16px;font-size:13px;cursor:pointer;background:#27ae60;color:#fff;border:none;border-radius:6px'>💾 保存完整配置</button>");
        sb.append("<button onclick='resetConfig()' style='padding:8px 16px;font-size:13px;cursor:pointer;background:#e74c3c;color:#fff;border:none;border-radius:6px'>🔄 重置为默认</button>");
        sb.append("<button onclick='applyUpdate()' style='padding:8px 16px;font-size:13px;cursor:pointer;background:#009688;color:#fff;border:none;border-radius:6px'>📥 写入远端配置</button>");
        sb.append("</div>");
        sb.append("<h3>➕ 快速新增单个版本</h3>");
        sb.append("<div style='display:grid;grid-template-columns:1fr 1fr;gap:8px;max-width:600px'>");
        sb.append("<input id='fv_version' placeholder='版本号 (如 8.0.80)' style='padding:8px;border:1px solid #ddd;border-radius:6px;box-sizing:border-box;width:100%'>");
        sb.append("<input id='fv_j1' placeholder='j1 类名 (如 hm0.j1)' style='padding:8px;border:1px solid #ddd;border-radius:6px;box-sizing:border-box;width:100%'>");
        sb.append("<input id='fv_c' placeholder='c 类名 (如 cl0.c)' style='padding:8px;border:1px solid #ddd;border-radius:6px;box-sizing:border-box;width:100%'>");
        sb.append("<input id='fv_a1' placeholder='a1 类名 (可选)' style='padding:8px;border:1px solid #ddd;border-radius:6px;box-sizing:border-box;width:100%'>");
        sb.append("<input id='fv_a7' placeholder='a7 类名 (可选)' style='padding:8px;border:1px solid #ddd;border-radius:6px;box-sizing:border-box;width:100%'>");
        sb.append("<input id='fv_j1_static' placeholder='j1_static_method (可选)' style='padding:8px;border:1px solid #ddd;border-radius:6px;box-sizing:border-box;width:100%'>");
        sb.append("<input id='fv_j1_instance' placeholder='j1_instance_method (可选)' style='padding:8px;border:1px solid #ddd;border-radius:6px;box-sizing:border-box;width:100%'>");
        sb.append("</div>");
        sb.append("<div style='display:flex;gap:8px;margin-top:8px;flex-wrap:wrap'>");
        sb.append("<button onclick='addVersion()' style='padding:8px 16px;font-size:13px;cursor:pointer;background:#9b59b6;color:#fff;border:none;border-radius:6px'>➕ 新增/更新版本</button>");
        sb.append("</div>");
        sb.append("<h3 style='margin-top:20px'>🗑️ 删除版本配置</h3>");
        sb.append("<div style='display:flex;gap:8px;align-items:center;flex-wrap:wrap'>");
        sb.append("<input id='del_version' placeholder='要删除的版本号' style='padding:8px;border:1px solid #ddd;border-radius:6px;width:200px;box-sizing:border-box'>");
        sb.append("<button onclick='deleteVersion()' style='padding:8px 16px;font-size:13px;cursor:pointer;background:#e74c3c;color:#fff;border:none;border-radius:6px'>🗑️ 删除</button>");
        sb.append("</div>");
        sb.append("<script>");
        sb.append("async function loadConfigToEditor(){");
        sb.append("  try{const r=await fetch('/config_raw');const t=await r.text();document.getElementById('configEditor').value=t;document.getElementById('configEditor').readOnly=false;}catch(e){alert('加载失败:'+e);}");
        sb.append("}");
        sb.append("async function saveFullConfig(){");
        sb.append("  const c=document.getElementById('configEditor').value;if(!c){alert('配置内容不能为空');return;}");
        sb.append("  try{const r=await fetch('/save_config?action=save&config='+encodeURIComponent(c));const d=await r.json();alert(d.msg);if(d.success)location.reload();}catch(e){alert('保存失败:'+e);}");
        sb.append("}");
        sb.append("async function addVersion(){");
        sb.append("  const v=document.getElementById('fv_version').value;const j=document.getElementById('fv_j1').value;const c=document.getElementById('fv_c').value;");
        sb.append("  const a1=document.getElementById('fv_a1').value;const a7=document.getElementById('fv_a7').value;");
        sb.append("  const js=document.getElementById('fv_j1_static').value;const ji=document.getElementById('fv_j1_instance').value;");
        sb.append("  if(!v||!j||!c){alert('版本号、j1、c 为必填项');return;}");
        sb.append("  let url='/save_config?action=add_version&version='+encodeURIComponent(v)+'&j1='+encodeURIComponent(j)+'&c='+encodeURIComponent(c);");
        sb.append("  if(a1)url+='&a1='+encodeURIComponent(a1);if(a7)url+='&a7='+encodeURIComponent(a7);if(js)url+='&j1_static_method='+encodeURIComponent(js);if(ji)url+='&j1_instance_method='+encodeURIComponent(ji);");
        sb.append("  try{const r=await fetch(url);const d=await r.json();alert(d.msg);if(d.success)location.reload();}catch(e){alert('操作失败:'+e);}");
        sb.append("}");
        sb.append("async function deleteVersion(){");
        sb.append("  const v=document.getElementById('del_version').value;if(!v){alert('请输入要删除的版本号');return;}");
        sb.append("  if(!confirm('确定删除版本 '+v+' 的配置吗？'))return;");
        sb.append("  try{const r=await fetch('/save_config?action=delete_version&version='+encodeURIComponent(v));const d=await r.json();alert(d.msg);if(d.success)location.reload();}catch(e){alert('操作失败:'+e);}");
        sb.append("}");
        sb.append("async function resetConfig(){");
        sb.append("  if(!confirm('确定重置为内置默认配置？此操作不可撤销！'))return;");
        sb.append("  try{const r=await fetch('/save_config?action=reset');const d=await r.json();alert(d.msg);location.reload();}catch(e){alert('操作失败:'+e);}");
        sb.append("}");
        sb.append("</script>");
        sb.append("<div class='footer'>");
        sb.append("© {SERVER_YEAR} wxcode 插件 v").append(ServerContext.PLUGIN_VERSION)
                .append(" | 服务器时间：{SERVER_TIME}");
        sb.append("</div>");
        sb.append("</div>");
        sb.append("</body>");
        sb.append("</html>");
        return sb.toString();
    }

    /**
     * 生成「配置更新」区块：一键检测、查看更新内容、选择是否更新、
     * 以及自动检测开关 / 间隔 / 自定义代理设置。
     */
    private void appendUpdateSection(StringBuilder sb) {
        sb.append("<h2 id='update'>🔄 配置更新检测</h2>");
        sb.append("<div id='updateBox' style='border:1px solid #e0e6ed;border-radius:10px;padding:16px;background:#fbfdff'>");
        // 状态行
        sb.append("<div style='display:flex;align-items:center;gap:10px;flex-wrap:wrap'>");
        sb.append("<span id='updateBadge' style='padding:4px 12px;border-radius:20px;font-size:13px;font-weight:bold;background:#eceff1;color:#607d8b'>未检测</span>");
        sb.append("<span id='updateMeta' style='color:#78909c;font-size:13px'></span>");
        sb.append("</div>");
        sb.append("<div id='updateSummary' style='margin-top:12px;font-size:14px;color:#37474f'></div>");
        sb.append("<div id='restartBox' style='display:none;margin-top:10px;padding:10px 12px;border-radius:8px;background:#fff3e0;border-left:4px solid #ff9800;color:#e65100;font-size:13px;line-height:1.6'></div>");
        // 按钮组：默认全部可见，由脚本按检测结果禁用/启用。
        // 不再用 display:none 隐藏——旧页面缓存或脚本异常都会让按钮凭空消失。
        sb.append("<div style='display:flex;gap:8px;margin-top:14px;flex-wrap:wrap'>");
        sb.append("<button id='btnCheck' onclick='checkUpdate(false)' style='padding:9px 18px;font-size:14px;cursor:pointer;background:#3498db;color:#fff;border:none;border-radius:6px'>🔍 立即检测</button>");
        sb.append("<button id='btnDetail' onclick='toggleUpdateDetail()' style='padding:9px 18px;font-size:14px;cursor:pointer;background:#607d8b;color:#fff;border:none;border-radius:6px'>👁 查看更新内容</button>");
        sb.append("<button id='btnDismiss' onclick='dismissUpdate()' style='padding:9px 18px;font-size:14px;cursor:pointer;background:#b0bec5;color:#fff;border:none;border-radius:6px'>🙈 忽略本次</button>");
        sb.append("</div>");
        // 写入入口单独一行，避开 flex 容器与敏感文案（见下方注释）。
        sb.append("<div id='applyRow' style='display:block;margin-top:12px'>");
        // 注意：不要用「立即更新」「升级」「下载」等字样做按钮文案。
        // 实测部分国产浏览器的广告过滤规则会把这类文字当作软件升级广告直接隐藏，
        // 导致按钮在源码与 HTTP 响应中都存在、但页面上看不见。
        // 这里改用中性的「写入」表述，并做成普通行内按钮样式。
        sb.append("<button id='btnApply' onclick='applyUpdate()'");
        sb.append(" style='display:inline-block;padding:10px 22px;font-size:14px;cursor:pointer;background:#27ae60;color:#fff;border:none;border-radius:6px'>");
        sb.append("📥 写入本地配置</button>");
        sb.append("<span id='applyHint' style='margin-left:10px;font-size:12px;color:#90a4ae'>检测到变化后点此应用，重启微信生效</span>");
        sb.append("</div>");
        // 备用入口：纯文字链接。若按钮仍被浏览器广告过滤隐藏，这个链接几乎不会被拦。
        sb.append("<div style='margin-top:8px;font-size:13px'>");
        sb.append("按钮不显示或点击无反应？用文字链接：<a href='javascript:void(0)' onclick='applyUpdate()'");
        sb.append(" style='color:#27ae60;text-decoration:underline;font-weight:bold'>写入本地配置</a>");
        sb.append("　<a href='javascript:void(0)' onclick='toggleUpdateDetail()' style='color:#546e7a;text-decoration:underline'>查看/收起明细</a>");
        sb.append("<div style='margin-top:6px;font-size:13px'>按钮被拦截时可用直达链接：<a href='/do_update' style='color:#009688;text-decoration:underline;font-weight:bold'>一键检测并写入</a></div>");
        sb.append("</div>");
        // 差异明细
        sb.append("<div id='updateDetail' style='display:none;margin-top:14px;border-top:1px dashed #cfd8dc;padding-top:12px'></div>");
        // 设置区
        sb.append("<div style='margin-top:16px;border-top:1px dashed #cfd8dc;padding-top:14px;font-size:13px;color:#37474f'>");
        sb.append("<div style='display:flex;align-items:center;gap:8px;flex-wrap:wrap;margin-bottom:10px'>");
        sb.append("<label style='display:flex;align-items:center;gap:6px;cursor:pointer'>");
        sb.append("<input type='checkbox' id='uvAuto' onchange='saveUpdateSettings()'> <span>微信启动后自动检测</span></label>");
        sb.append("<span style='color:#90a4ae'>间隔</span>");
        sb.append("<input type='number' id='uvInterval' min='1' max='168' value='6' onchange='saveUpdateSettings()' style='width:70px;padding:5px;border:1px solid #ddd;border-radius:6px'>");
        sb.append("<span style='color:#90a4ae'>小时</span>");
        sb.append("</div>");
        sb.append("<div style='display:flex;gap:8px;align-items:center;flex-wrap:wrap'>");
        sb.append("<span style='color:#90a4ae'>代理节点</span>");
        sb.append("<select id='uvProxySelect' onchange='uvProxySelectChanged()' style='padding:6px 8px;border:1px solid #ddd;border-radius:6px;min-width:200px;box-sizing:border-box'>");
        sb.append("<option value=''>直连优先（自动切换内置节点）</option>");
        for (String p : ConfigUpdater.PROXY_PREFIXES) {
            sb.append("<option value='").append(p).append("'>").append(p).append("</option>");
        }
        sb.append("<option value='__custom__'>✏️ 自定义输入…</option>");
        sb.append("</select>");
        sb.append("</div>");
        sb.append("<div id='uvProxyCustomRow' style='display:none;gap:8px;align-items:center;flex-wrap:wrap;margin-top:8px'>");
        sb.append("<span style='color:#90a4ae'>自定义代理</span>");
        sb.append("<input type='text' id='uvProxy' placeholder='例如 https://ghproxy.net' style='flex:1;min-width:200px;padding:6px 8px;border:1px solid #ddd;border-radius:6px;box-sizing:border-box'>");
        sb.append("</div>");
        sb.append("<div style='display:flex;gap:8px;align-items:center;flex-wrap:wrap;margin-top:8px'>");
        sb.append("<button onclick='saveUpdateSettings()' style='padding:6px 14px;font-size:13px;cursor:pointer;background:#7c4dff;color:#fff;border:none;border-radius:6px'>保存设置</button>");
        sb.append("<button onclick='testNotify()' style='padding:6px 14px;font-size:13px;cursor:pointer;background:#ff9800;color:#fff;border:none;border-radius:6px'>🔔 发送测试通知</button>");
        sb.append("<span id='uvSaved' style='color:#2e7d32;font-size:13px'></span>");
        sb.append("</div>");
        sb.append("<div style='margin-top:8px;color:#90a4ae;font-size:12px;line-height:1.7'>");
        sb.append("代理节点来自 <a href='").append(ConfigUpdater.PROXY_SOURCE_URL).append("' target='_blank'>github.akams.cn</a>；直连优先，失败会自动按顺序切换内置节点。<br>");
        sb.append("同一份配置内容只提醒一次并只主动弹窗一次，远端出现新版本才会再次提醒。<br>");
        sb.append("远端配置：<a href='").append(ConfigUpdater.REMOTE_CONFIG_URL).append("' target='_blank'>all_configs_domestic.json</a>");
        sb.append("</div>");
        sb.append("</div>");
        sb.append("</div>");
        // 脚本
        sb.append("<script>");
        sb.append("let uvLast=null;");
        sb.append("function uvSetBadge(text,bg,fg){const b=document.getElementById('updateBadge');b.textContent=text;b.style.background=bg||'#eceff1';b.style.color=fg||'#607d8b';}");
        sb.append("function uvFmtTime(t){return t?('上次检测：'+t):'尚未检测';}");
        sb.append("function escHtml(s){return String(s==null?'':s).replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;');}");
        sb.append("function uvRender(d,quiet){");
        sb.append("  uvLast=d;");
        sb.append("  if(d.error&&!d.hasPending){uvSetBadge('检测失败','#ffebee','#c62828');}");
        sb.append("  else if(d.hasUpdate){uvSetBadge('有更新','#e8f5e9','#2e7d32');}");
        sb.append("  else if(d.hasPending){uvSetBadge('已是最新','#eceff1','#455a64');}");
        sb.append("  else {uvSetBadge('未检测','#eceff1','#607d8b');}");
        sb.append("  document.getElementById('updateMeta').textContent=uvFmtTime(d.checkedAt)+(d.channel?('　通道：'+(d.channel==='direct'?'直连':d.channel)):'');");
        sb.append("  const added=(d.added||[]).length,updated=(d.updated||[]).length,removed=(d.removed||[]).length;");
        sb.append("  let sum='';");
        sb.append("  if(d.error){sum+='<div style=\"color:#c62828\">⚠️ '+d.error+'</div>';}");
        sb.append("  if(d.hasUpdate){");
        sb.append("    sum+='<div>远端共 <b>'+(d.remoteCount||0)+'</b> 个版本配置：';");
        sb.append("    if(added)sum+='<span style=\"color:#2e7d32;font-weight:bold\">新增 '+added+'</span> ';");
        sb.append("    if(updated)sum+='<span style=\"color:#ef6c00;font-weight:bold\">变更 '+updated+'</span> ';");
        sb.append("    if(removed)sum+='<span style=\"color:#c62828\">远端移除 '+removed+'</span> ';");
        sb.append("    sum+='，当前配置未变化 <b>'+(d.unchangedCount||0)+'</b> 个。</div>';");
        sb.append("    sum+='<div style=\"margin-top:6px;color:#607d8b\">点「查看更新内容」逐条核对；检测到更新时会弹窗询问是否写入，也可用下方「一键检测并写入」，写入后需重启微信生效。</div>';");
        sb.append("  } else if(d.hasPending){");
        sb.append("    sum+='<div style=\"color:#546e7a\">本地配置与远端一致（共 '+(d.remoteCount||0)+' 个版本），无需更新。</div>';");
        sb.append("  } else if(!d.error){sum+='<div style=\"color:#546e7a\">点击「立即检测」联网比对远端完整配置。</div>';}");
        sb.append("  document.getElementById('updateSummary').innerHTML=sum;");
        sb.append("  const rb=document.getElementById('restartBox');");
        sb.append("  if(rb){");
        sb.append("    if(d.restartRequired){rb.style.display='block';rb.style.background='#fff3e0';rb.style.borderLeftColor='#ff9800';rb.style.color='#e65100';rb.innerHTML='⚠️ 配置已修改，<b>需重启微信后生效</b>'+(d.activeConfigAt?('（本次运行加载于 '+escHtml(d.activeConfigAt)+'）'):'')+'<br>重启微信后此提示会自动消失。';}");
        sb.append("    else if(d.activeConfigAt){rb.style.display='block';rb.style.background='#e8f5e9';rb.style.borderLeftColor='#2e7d32';rb.style.color='#1b5e20';rb.innerHTML='✅ 当前配置已于 '+escHtml(d.activeConfigAt)+' 加载生效';}");
        sb.append("    else{rb.style.display='none';}");
        sb.append("  }");
        sb.append("  const canApply=!!(d.hasUpdate&&d.hasPending);");
        sb.append("  const btnApply=document.getElementById('btnApply');");
        sb.append("  if(btnApply){");
        sb.append("    btnApply.style.opacity=canApply?'1':'0.5';");
        sb.append("    btnApply.style.background=canApply?'#27ae60':'#9e9e9e';");
        sb.append("    btnApply.setAttribute('aria-disabled',canApply?'false':'true');");
        sb.append("    btnApply.disabled=!canApply;");
        sb.append("    btnApply.title=canApply?'应用远端配置到本地':'没有可应用的更新，请先点「立即检测」';");
        sb.append("    btnApply.textContent=canApply?'📥 写入本地配置':'📥 写入本地配置（暂无可写）';");
        sb.append("  }");
        sb.append("  const hint=document.getElementById('applyHint');");
        sb.append("  if(hint){hint.textContent=canApply?'将把远端配置写入本地对应版本，应用后需重启微信':'检测到更新后这里才能点';}");
        sb.append("  const btnDismiss=document.getElementById('btnDismiss');");
        sb.append("  if(btnDismiss){btnDismiss.disabled=!d.hasPending;btnDismiss.style.opacity=d.hasPending?'1':'0.45';}");
        sb.append("  if(!d.hasUpdate){document.getElementById('updateDetail').style.display='none';document.getElementById('btnDetail').textContent='👁 查看更新内容';}");
        sb.append("  document.getElementById('btnCheck').disabled=false;");
        sb.append("  document.getElementById('btnCheck').textContent='🔍 立即检测';");
        sb.append("  if(uvLast&&typeof uvLast.autoEnabled==='boolean'){document.getElementById('uvAuto').checked=uvLast.autoEnabled;}");
        sb.append("  if(uvLast&&uvLast.intervalHours){document.getElementById('uvInterval').value=uvLast.intervalHours;}");
        sb.append("  uvSyncProxyUi((uvLast&&uvLast.customProxy)?uvLast.customProxy:'');");
        sb.append("}");
        sb.append("function uvSyncProxyUi(value){");
        sb.append("  const sel=document.getElementById('uvProxySelect');");
        sb.append("  const row=document.getElementById('uvProxyCustomRow');");
        sb.append("  const inp=document.getElementById('uvProxy');");
        sb.append("  const custom=!!value;");
        sb.append("  let matched=false;");
        sb.append("  if(sel){for(let i=0;i<sel.options.length;i++){if(sel.options[i].value===value){matched=true;break;}}}");
        sb.append("  if(inp){inp.value=custom?value:'';}");
        sb.append("  if(row){row.style.display=(custom&&!matched)?'flex':'none';}");
        sb.append("  if(sel){sel.value=custom?(matched?value:'__custom__'):'';}");
        sb.append("}");
        sb.append("function uvProxySelectChanged(){");
        sb.append("  const sel=document.getElementById('uvProxySelect');");
        sb.append("  const row=document.getElementById('uvProxyCustomRow');");
        sb.append("  const inp=document.getElementById('uvProxy');");
        sb.append("  if(sel&&sel.value==='__custom__'){if(row)row.style.display='flex';if(inp)inp.focus();}");
        sb.append("  else{if(row)row.style.display='none';if(inp)inp.value='';}");
        sb.append("}");
        sb.append("function uvDetailHtml(d){");
        sb.append("  const esc=s=>String(s==null?'':s).replace(/&/g,'&amp;').replace(/</g,'&lt;').replace(/>/g,'&gt;');");
        sb.append("  const nameOf=a=>(typeof a==='string')?a:(a&&a.version)||'';");
        sb.append("  let h='';");
        sb.append("  if((d.added||[]).length){");
        sb.append("    h+='<div style=\"font-weight:bold;color:#2e7d32;margin-bottom:6px\">➕ 远端新增版本（'+d.added.length+'）</div>';");
        sb.append("    d.added.forEach(a=>{");
        sb.append("      const ver=nameOf(a), fields=(a&&a.fields)||null;");
        sb.append("      h+='<div style=\"margin-bottom:10px\"><code style=\"font-weight:bold;background:#e8f5e9;padding:2px 6px;border-radius:4px\">'+esc(ver)+'</code>';");
        sb.append("      if(fields){");
        sb.append("        h+='<table style=\"margin-top:4px;font-size:13px\">';");
        sb.append("        Object.keys(fields).forEach(k=>{");
        sb.append("          h+='<tr><td style=\"padding:4px 8px;color:#607d8b;white-space:nowrap\">'+esc(k)+'</td>';");
        sb.append("          h+='<td style=\"padding:4px 8px;font-family:monospace;color:#2e7d32;word-break:break-all\">'+esc(fields[k])+'</td></tr>';");
        sb.append("        });");
        sb.append("        h+='</table>';");
        sb.append("      }");
        sb.append("      h+='</div>';");
        sb.append("    });");
        sb.append("  }");
        sb.append("  if((d.updated||[]).length){");
        sb.append("    h+='<div style=\"font-weight:bold;color:#ef6c00;margin-bottom:6px\">✏️ 已有版本字段变更（'+d.updated.length+'）</div>';");
        sb.append("    d.updated.forEach(u=>{");
        sb.append("      h+='<div style=\"margin-bottom:10px\"><code style=\"font-weight:bold\">'+esc(u.version)+'</code><table style=\"margin-top:4px;font-size:13px\">';");
        sb.append("      (u.changes||[]).forEach(c=>{");
        sb.append("        h+='<tr><td style=\"padding:4px 8px;color:#607d8b\">'+esc(c.field)+'</td>';");
        sb.append("        h+='<td style=\"padding:4px 8px;word-break:break-all\"><span style=\"color:#c62828;text-decoration:line-through\">'+esc(c.from||'（无）')+'</span> → <span style=\"color:#2e7d32;font-weight:bold\">'+esc(c.to||'（无）')+'</span></td></tr>';");
        sb.append("      });");
        sb.append("      h+='</table></div>';");
        sb.append("    });");
        sb.append("  }");
        sb.append("  if((d.removed||[]).length){");
        sb.append("    h+='<div style=\"font-weight:bold;color:#c62828;margin:8px 0 6px\">➖ 远端已移除（本地仍保留，不会自动删除）</div>';");
        sb.append("    h+='<div>'+d.removed.map(v=>'<code style=\"background:#ffebee;padding:2px 6px;border-radius:4px;margin:2px\">'+esc(nameOf(v))+'</code>').join(' ')+'</div>';");
        sb.append("  }");
        sb.append("  return h||'<div style=\"color:#90a4ae\">没有可展示的差异</div>';");
        sb.append("}");
        sb.append("function toggleUpdateDetail(){");
        sb.append("  const box=document.getElementById('updateDetail');");
        sb.append("  if(box.style.display==='none'){box.innerHTML=uvDetailHtml(uvLast||{});box.style.display='block';document.getElementById('btnDetail').textContent='🙈 收起更新内容';}");
        sb.append("  else {box.style.display='none';document.getElementById('btnDetail').textContent='👁 查看更新内容';}");
        sb.append("}");
        sb.append("async function loadUpdateState(){");
        sb.append("  try{const r=await fetch('/update_state');const d=await r.json();uvRender(d,true);uvAskApply(d);}catch(e){}");
        sb.append("}");
        sb.append("async function checkUpdate(silent){");
        sb.append("  const btn=document.getElementById('btnCheck');");
        sb.append("  if(!silent){btn.disabled=true;btn.textContent='⏳ 检测中...';uvSetBadge('检测中','#fff8e1','#f57f17');}");
        sb.append("  try{const r=await fetch('/check_update');const d=await r.json();uvRender(d,silent);if(!silent)uvAskApply(d);}");
        sb.append("  catch(e){uvSetBadge('检测失败','#ffebee','#c62828');document.getElementById('updateSummary').innerHTML='<div style=\"color:#c62828\">❌ 请求失败：'+e+'</div>';btn.disabled=false;btn.textContent='🔍 立即检测';}");
        sb.append("}");
        sb.append("function uvAskApply(d){");
        sb.append("  if(!(d&&d.hasUpdate&&d.hasPending&&d.needsPrompt))return;");
        sb.append("  const digest=d.digest||'';");
        sb.append("  const mark=()=>{if(digest){try{fetch('/prompt_seen?digest='+encodeURIComponent(digest));}catch(e){}}};");
        sb.append("  const a=(d.added||[]).length,u=(d.updated||[]).length,r=(d.removed||[]).length;");
        sb.append("  let msg='发现远端配置更新：新增 '+a+' 个版本，变更 '+u+' 个版本';");
        sb.append("  if(r)msg+='，远端移除 '+r+' 个版本';");
        sb.append("  msg+='。\\n\\n是否现在写入本地配置？\\n点「确定」立即写入（重启微信后生效）；点「取消」先查看更新内容。\\n（同一版本只弹窗一次）';");
        sb.append("  mark();");
        sb.append("  if(confirm(msg)){applyUpdate(true);}");
        sb.append("  else{const box=document.getElementById('updateDetail');if(box&&box.style.display==='none')toggleUpdateDetail();}");
        sb.append("}");
        sb.append("async function applyUpdate(skipConfirm){");
        sb.append("  const btn=document.getElementById('btnApply');");
        sb.append("  if(btn&&btn.getAttribute('aria-disabled')==='true'){alert('当前没有可应用的更新，请先点「立即检测」');return;}");
        sb.append("  if(!skipConfirm&&!confirm('将用远端配置覆盖对应版本的本地配置（未涉及的版本保持原样）。\\n更新后需重启微信生效，确定继续？'))return;");
        sb.append("  if(btn){btn.setAttribute('aria-disabled','true');btn.style.opacity='0.6';btn.textContent='⏳ 应用中...';}");
        sb.append("  try{const r=await fetch('/apply_update');const d=await r.json();");
        sb.append("    if(d.success){if(uvLast&&uvLast.digest){try{fetch('/prompt_seen?digest='+encodeURIComponent(uvLast.digest));}catch(e){}}alert(d.msg||'更新完成');location.reload();}");
        sb.append("    else{alert('更新失败：'+(d.error||d.msg||'未知错误'));if(btn){btn.setAttribute('aria-disabled','false');btn.style.opacity='1';btn.textContent='📥 写入本地配置';}}");
        sb.append("  }catch(e){alert('更新失败：'+e);if(btn){btn.setAttribute('aria-disabled','false');btn.style.opacity='1';btn.textContent='📥 写入本地配置';}}");
        sb.append("}");
        sb.append("async function dismissUpdate(){");
        sb.append("  try{await fetch('/dismiss_update');uvSetBadge('已忽略','#eceff1','#78909c');document.getElementById('btnDismiss').style.display='none';document.getElementById('updateSummary').innerHTML+='<div style=\"margin-top:6px;color:#78909c\">已忽略本次提醒，该内容不再通知；远端有新版本时会再次提醒。</div>';}catch(e){alert('操作失败：'+e);}");
        sb.append("}");
        sb.append("async function testNotify(){");
        sb.append("  try{const r=await fetch('/test_notify');const d=await r.json();alert(d.msg||(d.success?'已发送':'发送失败'));}");
        sb.append("  catch(e){alert('请求失败：'+e);}");
        sb.append("}");
        sb.append("async function saveUpdateSettings(){");
        sb.append("  const auto=document.getElementById('uvAuto').checked?1:0;");
        sb.append("  const iv=document.getElementById('uvInterval').value||6;");
        sb.append("  const sel=document.getElementById('uvProxySelect');");
        sb.append("  const custom=document.getElementById('uvProxy').value||'';");
        sb.append("  const px=(sel&&sel.value==='__custom__')?custom.trim():(sel?sel.value:'');");
        sb.append("  const tip=document.getElementById('uvSaved');");
        sb.append("  try{const r=await fetch('/update_settings?auto='+auto+'&interval='+encodeURIComponent(iv)+'&proxy='+encodeURIComponent(px));const d=await r.json();");
        sb.append("    if(d.error){alert('保存失败：'+d.error);return;}");
        sb.append("    if(uvLast){uvLast.autoEnabled=d.autoEnabled;uvLast.intervalHours=d.intervalHours;uvLast.customProxy=d.customProxy;}");
        sb.append("    document.getElementById('uvAuto').checked=!!d.autoEnabled;");
        sb.append("    document.getElementById('uvInterval').value=d.intervalHours||6;");
        sb.append("    uvSyncProxyUi(d.customProxy||'');");
        sb.append("    if(tip){tip.textContent='✅ 已保存';setTimeout(()=>{tip.textContent='';},2000);}");
        sb.append("  }catch(e){alert('保存失败：'+e);}");
        sb.append("}");
        sb.append("loadUpdateState();");
        sb.append("</script>");
    }
}
