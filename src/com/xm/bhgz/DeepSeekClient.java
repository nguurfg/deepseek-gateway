package com.xm.bhgz;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import android.util.Base64;
import org.json.JSONObject;
import com.deepseek.crypto.PowCalculator;

/**
 * DeepSeek 官方私有 API 客户端: 登录/建会话/取PoW挑战/调用librscrypto.so算PoW/联网搜索(SSE)。
 * 纯标准库+android.jar(org.json)实现。
 */
public class DeepSeekClient {
    private static final String BASE = "https://chat.deepseek.com/api/v0";
    private static final StringBuilder DBG = new StringBuilder();
    public static String dbgSnapshot() { return DBG.toString(); }
    private static void dbg(String t) {
        DBG.append(t).append("\n");
        if (DBG.length() > 4000) DBG.delete(0, DBG.length() - 4000);
    }

    private String token = "";   // 登录后写入, 后续对话用最新 token
    // 上下文: 最近一次会话的 message id (作下一轮 parent), key = session id
    // 上下文(按抓包确认): chat_session_id 全程不变, parent_message_id = 上一轮 response_message_id
    // 用「首条 user 消息哈希」做 key, 区分不同对话。多轮对话复用实现上下文。
    private final java.util.Map<String,String> ctxSession = new java.util.HashMap<String,String>(); // key -> chat_session_id
    private final java.util.Map<String,Long>   ctxParent  = new java.util.HashMap<String,Long>();   // key -> parent_message_id
    private String lastSessionKey = null; // 最近一次对话 key
    private String lastWorkspaceId = null; // 最近一次打开 APK 工作区的 workspaceId(供后续工具自动补全)
    private String lastApkPath = null; // 最近打开/列出的目标APK路径
    private String lastOpenLocator = null; // 最近成功读取的 locator(如 AndroidManifest.xml), 供 open 后自动延续
    private static final String
        DID = "vpI+d2Vbn+LZExG5CUvDkZvv1yGBzKJDs/tfv/lYVMM=";

    // ---- Pow 输入打包: 挑战4字段 -> (a,b,seed)。默认挑战结构，若PoW校验不过改这里 ----
    public static String packA(String challenge, String salt, String signature, String target, int diff) {
        return challenge + salt;
    }
    public static String packB(String challenge, String salt, String signature, String target, int diff) {
        return signature + target;
    }
    public static long packSeed(String challenge, String salt, String signature, String target, int diff) {
        return diff;
    }

    public void setToken(String t) { this.token = t; }
    public String getToken() { return token; }

    /** 邮箱+密码登录, 成功返回 token 并写入实例。 */
    public String login(String email, String password) throws Exception {
        JSONObject o = new JSONObject(http("POST", "/users/login",
                new JSONObject().put("email", email).put("password", password)
                    .put("device_id", DID).put("os", "android").toString(),
                headers(true, null, null, null)));
        JSONObject user = o.getJSONObject("data").getJSONObject("biz_data").getJSONObject("user");
        token = user.getString("token");
        return token;
    }

    /** OpenAI 兼容: 解析 /v1/chat/completions 请求 -> DeepSeek 私有API -> 返回 OpenAI JSON。 */
    public String openAiChat(String body) throws Exception {
        JSONObject req = new JSONObject(body);
        String model = req.optString("model", "快速");
        android.util.Log.d("DSGW", "openAiChat model=" + model);
        String modelType = mapModelType(model);
        boolean stream = req.optBoolean("stream", false);
        org.json.JSONArray msgs = req.optJSONArray("messages");
        String prompt = buildPrompt(msgs);
        if (token == null || token.length() == 0) return openAiError("请先登录获取token");
        try {
            if ("hybrid".equals(modelType)) {
                return runHybrid(prompt, stream, msgs);
            }
            String toolDefs = extractToolDefs(msgs);
            String toolRes = extractToolResults(msgs);
            String toolList2 = buildToolListFromReq(req);
            boolean hasTools2 = req.optJSONArray("tools") != null && req.optJSONArray("tools").length() > 0;
            if (toolRes != null || hasTools2) {
                learnFromToolResults(toolRes);
                prompt = buildToolPrompt(prompt, toolDefs, toolRes, toolList2);
                return completeMcp(prompt, toolDefs, toolRes, toolList2);
            }
            String sid = createSession();
            PowChallenge pc = getPowChallenge();
            long ans = solvePow(pc);
            String sse = chat(sid, prompt, modelType, true, ans, pc);
            String[] parts = parseSse(sse);
            String answerTxt = (parts[1] != null && parts[1].length() > 0) ? parts[1] : sse;
            String thinkTxt = parts[0] != null ? parts[0] : "";
            return buildOpenAiJson(modelType, thinkTxt, answerTxt);
        } catch (Exception e) {
            return openAiError("内部: " + e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    /** 混合编排: 识图(vision, 若有图) + 快速(联网搜索) + 专家(深度思考)。 */
    private String runHybrid(String prompt, boolean stream, org.json.JSONArray msgs) throws Exception {
        String sid = createSession();
        String visionNote = "";

        // 阶段0: 若带图 -> 上传识图
        String imgBase64 = extractImageBase64(msgs);
        if (imgBase64 != null && imgBase64.length() > 0) {
            try {
                String fileId = uploadImage(imgBase64);
                if (fileId != null && fileId.length() > 0) {
                    String[] v = completionRef(sid, "请描述这张图片的内容，识别图中的文字、物体、场景，并给出尽可能详细准确的描述。", "vision", false, fileId);
                    String desc = (v[1] != null && v[1].length() > 0) ? v[1] : v[0];
                    visionNote = "\n\n用户上传了图片，图片识别结果：\n" + trimLong(desc, 2000);
                }
            } catch (Exception e) { visionNote = "\n\n（图片识别失败，已忽略图片）"; }
        }

        // 阶段1: 快速模型 联网搜索
        String[] s1 = completion(sid, prompt, "default", true);
        String searchAnswer = (s1[1] != null && s1[1].length() > 0) ? s1[1] : (s1[0] != null ? s1[0] : "");
        // 阶段2: 专家模型 深度思考(注入搜索资料 + 图片描述)
        String expertPrompt = "用户问题：\n" + prompt
            + visionNote
            + "\n\n以下是用联网搜索获取到的资料：\n" + trimLong(searchAnswer, 4000)
            + "\n\n请结合以上搜索资料" + (visionNote.length() > 0 ? "与图片识别结果" : "")
            + "进行深度思考，给出最终严谨、条理清晰、有依据的回答。";
        String[] s2 = completion(sid, expertPrompt, "expert", false);
        String thinkTxt = s2[0] != null ? s2[0] : "";
        String answerTxt = (s2[1] != null && s2[1].length() > 0) ? s2[1] : expertPrompt;
        return buildOpenAiJson("expert", thinkTxt, answerTxt);
    }

    private String[] completionRef(String sid, String prompt, String modelType, boolean search, String fileId) throws Exception {
        PowChallenge pc = getPowChallenge();
        long ans = solvePow(pc);
        org.json.JSONArray ref = new org.json.JSONArray();
        ref.put(fileId);
        String sse = chatRef(sid, prompt, modelType, search, ref, ans, pc);
        return parseSse(sse);
    }

    private String[] completion(String sid, String prompt, String modelType, boolean search) throws Exception {
        PowChallenge pc = getPowChallenge();
        long ans = solvePow(pc);
        String sse = chat(sid, prompt, modelType, search, ans, pc);
        return parseSse(sse);
    }

    /** 从 messages 提取 tools 定义(OpenAI 标准), 转成提示词清单。 */
    /** 从请求提取工具清单(OpenAI 顶层 tools), 拼成给模型的说明。 */
    private String extractToolDefs(org.json.JSONArray msgs) throws Exception {
        // 兼容: 若请求体中 messages 里的 system 预置了工具描述也一并返回
        if (msgs == null) return null;
        for (int i = 0; i < msgs.length() && i < 4; i++) {
            JSONObject m = msgs.optJSONObject(i);
            if (m == null || !"system".equals(m.optString("role"))) continue;
            String content = m.optString("content", "");
            if (content != null && content.length() > 0 && content.contains("工具")) return content;
        }
        return null;
    }

    /** 从 messages 提取工具执行结果(tool role), 并收集已调用工具名。 */
    private String extractToolResults(org.json.JSONArray msgs) throws Exception {
        if (msgs == null) return null;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < msgs.length(); i++) {
            JSONObject m = msgs.optJSONObject(i);
            if (m == null) continue;
            String role = m.optString("role", "");
            if ("tool".equals(role)) {
                String name = m.optString("name", "");
                String tid = m.optString("tool_call_id", "");
                Object c = m.opt("content");
                sb.append("### 工具[").append(name).append("] (id=").append(tid).append(") 返回:\n")
                  .append(trimLong(toStringSafe(c), 4000)).append("\n\n");
            }
        }
        return sb.length() > 0 ? sb.toString() : null;
    }

    private static String toStringSafe(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    /** 拼出注入工具清单 + 工具调度指令。toolList 为顶层 tools 文本(可能较长, 截取)。 */
    private String buildToolPrompt(String prompt, String toolDefs, String toolRes, String toolList) {
        StringBuilder sb = new StringBuilder();
        if (toolList != null && toolList.length() > 0) {
            sb.append(trimLong(toolList, 6000)).append("\n\n");
        } else if (toolDefs != null && toolDefs.length() > 0) {
            sb.append("以下是你可用的工具清单：\n").append(trimLong(toolDefs, 6000)).append("\n\n");
        }
        if (toolRes != null && toolRes.length() > 0) {
            // 已拿到部分工具结果 -> 若还需信息可继续调工具, 信息足够则给最终答案
            sb.append("以下是工具返回的结果（可能只是部分）：\n").append(toolRes).append("\n\n");
            sb.append("请根据这些结果继续完成用户的任务。如果**还需要更多数据**（如再读文件、再搜索、再打开某类），请继续用 [[CALL:工具名|{...}]] 调用工具；\n");
            sb.append("如果**信息已足够**，请直接给出完整、严谨、可用的最终答案，不要再调用工具。\n\n");
        } else {
            sb.append("你是执行任务的 AI 助手，手头有下面这些工具可调用。请遵循：\n");
            sb.append("1. 发起任务后，**主动、连续地**调用所需工具，**不要中途停下来反问用户要做什么或怎么继续**。\n");
            sb.append("2. 例如分析一个 APK：先用列表工具找到目标APK -> 再用 mt_apk_open 打开它(给出 path/temporary) -> 用 mt_apk_read_text 读 AndroidManifest.xml 和关键类 -> 用 mt_apk_search 查关键字符串/权限/签名，**一路分析到底，最后给出完整结论**。\n");
            sb.append("3. 工具名必须**原样使用上面的完整名称**（含前缀，如 mcp__mt__mt_apk_open），不要截断、不要自己改名。\n");
            sb.append("4. 发起调用时单独输出一行，格式：\n");
            sb.append("[[CALL:工具名|{\"参数1\":\"值1\",\"参数2\":\"值2\"}]]\n");
            sb.append("若需并行调用多个工具，可连续写多行 [[CALL...]]。\n");
            sb.append("5. **分页必读**：mt_apk_read_text / mt_apk_list / mt_apk_search 等读取较长的内容时，结果会被分页返回。\n");
            sb.append("   如果返回结果里出现 \"hasMore\":true 或 \"nextCursor\":...，说明还有下一页。**必须**继续用 mt_apk_continue 调用，并把上一页结果里的 nextCursor 原样作为参数传给它，直到 hasMore 为 false 才说明读全了。\n");
            sb.append("   读 AndroidManifest.xml 或长类时，把 limit 设大（如 limit:2000, maxChars:130000），避免过早分页。\n");
            sb.append("6. 拿到工具返回结果后，**继续**用工具或据此分析，直到任务完成，再给出最终中文答案。\n\n");
        }
        sb.append("用户请求：\n").append(prompt);
        return sb.toString();
    }

    private static String trimLong(String str, int max) {
        if (str == null) return "";
        if (str.length() <= max) return str;
        return str.substring(0, max) + "…";
    }

    /** 解析模型输出里的一个或多个 [[CALL:name|{args}]] 标记, 转成标准 tool_calls JSON 数组(支持并行)。 */
    private org.json.JSONArray parseMcpCalls(String content, String toolList) throws Exception {
        if (content == null || content.length() == 0) return null;
        // 收集完整工具名列表(用于补全 DeepSeek 可能截断的名字)
        java.util.List<String> fullNames = new java.util.ArrayList<String>();
        if (toolList != null) {
            java.util.Set<String> seen = new java.util.HashSet<String>();
            java.util.regex.Matcher nm2 = java.util.regex.Pattern.compile("mcp__[A-Za-z0-9_.]*|[a-z]+__[a-z0-9_]+").matcher(toolList);
            while (nm2.find()) { String t = nm2.group(); if (!seen.contains(t)) { seen.add(t); fullNames.add(t); } }
            java.util.regex.Matcher nm3 = java.util.regex.Pattern.compile("[a-zA-Z][a-zA-Z0-9_]{2,}").matcher(toolList);
            while (nm3.find()) { String t = nm3.group(); if (t.indexOf("_") >= 0 && !seen.contains(t)) { seen.add(t); fullNames.add(t); } }
        }
        org.json.JSONArray out = new org.json.JSONArray();
        String txt = content;
        int pos = 0;
        while (true) {
            int start = txt.indexOf("[[CALL:", pos);
            if (start < 0) break;
            int end = txt.indexOf("]]", start);
            if (end < 0) end = txt.length();
            String inner = txt.substring(start + 7, end).trim();
            int sep = inner.indexOf('|');
            String name, argsStr;
            if (sep >= 0) { name = inner.substring(0, sep).trim(); argsStr = inner.substring(sep + 1).trim(); }
            else { name = inner; argsStr = "{}"; }
            if (name.length() > 0) {
                String finalName = name;
                String best = null; int bestLen = -1;
                for (String fn : fullNames) {
                    if (fn.equalsIgnoreCase(name)) { best = fn; break; }
                    if (fn.toLowerCase().contains(name.toLowerCase()) && fn.length() > bestLen) { bestLen = fn.length(); best = fn; }
                }
                if (best != null) finalName = best;
                JSONObject args = new JSONObject();
                if (argsStr.length() > 0 && argsStr.startsWith("{")) {
                    try { args = new JSONObject(argsStr); } catch (Exception e) { args = new JSONObject(); }
                }
                // 自动补全关键参数(网关记住上次 open/read 的上下文, 让 DeepSeek 不用每次都从零传)
                String lower = finalName.toLowerCase();
                if (lower.contains("read_text") || lower.contains("read_bytes") || lower.contains("list")
                        || lower.contains("search") || lower.contains("dex_xref") || lower.contains("dex_outline")
                        || lower.contains("resource_read") || lower.contains("resource_xref") || lower.contains("native_")
                        || lower.contains("edit_open") || lower.contains("continue")) {
                    if (!args.has("workspaceId") && lastWorkspaceId != null) args.put("workspaceId", lastWorkspaceId);
                    if (!args.has("editSessionId")) args.put("editSessionId", "");
                    if (lower.contains("read_text") || lower.contains("read_bytes")) {
                        if (!args.has("limit")) args.put("limit", 2000);
                        if (!args.has("maxChars")) args.put("maxChars", 130000);
                        if (lower.contains("read_text") && !args.has("startLine")) args.put("startLine", 0);
                        if (lower.contains("read_text") && !args.has("startColumn")) args.put("startColumn", 0);
                    }
                }
                if ((lower.contains("open") || lower.contains("list_available")) && !lower.contains("edit_open")) {
                    if (!args.has("path") && lastApkPath != null) args.put("path", lastApkPath);
                    if (!args.has("temporary")) args.put("temporary", false);
                }
                JSONObject call = new JSONObject();
                call.put("id", "call_" + System.nanoTime());
                call.put("type", "function");
                JSONObject fn = new JSONObject();
                fn.put("name", finalName);
                fn.put("arguments", args.toString());
                call.put("function", fn);
                out.put(call);
            }
            pos = end + 2;
        }
        return out.length() > 0 ? out : null;
    }

    /** 从 RikkaHub 回传的工具执行结果里提取并记住 workspaceId / apkPath / locator, 供后续工具自动补全。 */
    private void learnFromToolResults(String toolRes) {
        if (toolRes == null || toolRes.length() == 0) return;
        try {
            java.util.regex.Matcher w = java.util.regex.Pattern.compile("\"workspaceId\"\\s*:\\s*\"([^\"]+)\"").matcher(toolRes);
            if (w.find() && w.group(1) != null && w.group(1).length() > 0 && !"null".equals(w.group(1))) lastWorkspaceId = w.group(1);
        } catch (Exception e) {}
        try {
            java.util.regex.Matcher p = java.util.regex.Pattern.compile("\"(path|apkFileName)\"\\s*:\\s*\"([^\"]+)\"").matcher(toolRes);
            if (p.find() && p.group(2) != null && p.group(2).length() > 0 && p.group(2).endsWith(".apk")) lastApkPath = p.group(2);
        } catch (Exception e) {}
        try {
            java.util.regex.Matcher l = java.util.regex.Pattern.compile("\"locator\"\\s*:\\s*\"([^\"]+)\"").matcher(toolRes);
            if (l.find() && l.group(1) != null && l.group(1).length() > 0) lastOpenLocator = l.group(1);
        } catch (Exception e) {}
        if (lastWorkspaceId != null) dbg("[mcp] 记住 workspace=" + lastWorkspaceId + " apk=" + lastApkPath);
    }

    /** 流式: 让 DeepSeek 输出(可能含 [[CALL:]]), 若含调用则发标准增量 tool_calls 并终止, 否则流式正文。 */
    /** 流式: 真流式读 DeepSeek, THINK 实时转发, 正文缓存后检测 [[CALL:]]。 */
    private void streamMcp(OutputStream os, String prompt, String modelType, String toolDefs, String toolList) throws Exception {
        // DeepSeek 私有接口没有 hybrid 类型, 混合在 MCP 里归一化为 default(带搜索提示词由 prompt 决定)
        if ("hybrid".equals(modelType)) modelType = "default";
        String id = "chatcmpl-" + System.currentTimeMillis();
        long created = System.currentTimeMillis() / 1000L;
        // 复用流式读取(像 streamDeepSeek 一样), 离线捕获 response_message_id
        String ctxKey = "_mcp_" + Math.abs(prompt.hashCode());
        String sid = createSession();
        ctxSession.put(ctxKey, sid);
        PowChallenge pc = getPowChallenge();
        long ans = solvePow(pc);
        JSONObject pow = new JSONObject();
        pow.put("algorithm", pc.algorithm); pow.put("challenge", pc.challenge);
        pow.put("salt", pc.salt); pow.put("signature", pc.signature);
        pow.put("answer", ans); pow.put("target_path", pc.target_path);
        String powB64 = Base64.encodeToString(pow.toString().getBytes("UTF-8"), Base64.NO_WRAP);
        JSONObject bodyObj = new JSONObject();
        bodyObj.put("chat_session_id", sid);
        bodyObj.put("parent_message_id", JSONObject.NULL);
        bodyObj.put("prompt", prompt);
        bodyObj.put("ref_file_ids", new org.json.JSONArray());
        bodyObj.put("thinking_enabled", true);
        bodyObj.put("search_enabled", false);
        bodyObj.put("audio_id", JSONObject.NULL);
        bodyObj.put("preempt", false);
        bodyObj.put("model_type", modelType);
        bodyObj.put("action", JSONObject.NULL);
        java.util.Map<String,String> h = headers(false, token, "x-ds-pow-response", powB64);
        URL u = new URL(BASE + "/chat/completion");
        HttpURLConnection c = (HttpURLConnection) u.openConnection();
        c.setRequestMethod("POST");
        c.setConnectTimeout(20000); c.setReadTimeout(300000);
        c.setDoOutput(true);
        for (java.util.Map.Entry<String,String> et : h.entrySet()) c.setRequestProperty(et.getKey(), et.getValue());
        OutputStream pos = c.getOutputStream();
        pos.write(bodyObj.toString().getBytes("UTF-8")); pos.flush(); pos.close();
        InputStream is = c.getInputStream();
        BufferedReader r = new BufferedReader(new InputStreamReader(is, "UTF-8"));
        java.util.Map<Integer,String> fragType = new java.util.HashMap<Integer,String>();
        int lastId = -1;
        StringBuilder bodyBuf = new StringBuilder();
        StringBuilder thinkBuf = new StringBuilder();
        boolean sawRole = false;
        String line;
        while ((line = r.readLine()) != null) {
            if (!line.startsWith("data: ")) continue;
            String payload = line.substring(6).trim();
            JSONObject o;
            try { o = new JSONObject(payload); } catch (Exception ex) { continue; }
            if (o.has("response_message_id")) {
                long rm = o.optLong("response_message_id", -1);
                if (rm > 0) {
                    String ck = lastSessionKey != null ? lastSessionKey : ctxKey;
                    if (ck != null) { ctxParent.put(ck, Long.valueOf(rm)); dbg("[mcp] parent=" + rm); }
                }
            }
            Object v = o.opt("v");
            if (v instanceof org.json.JSONArray) {
                org.json.JSONArray arr = (org.json.JSONArray) v;
                int last = lastId;
                for (int i = 0; i < arr.length(); i++) {
                    Object it = arr.opt(i);
                    if (it instanceof JSONObject) {
                        JSONObject f = (JSONObject) it;
                        int fid = f.optInt("id", last);
                        String type = f.optString("type", "");
                        String content = f.optString("content", "");
                        if (type.length() > 0) fragType.put(Integer.valueOf(fid), type);
                        if (content != null && content.length() > 0) {
                            if (isBodyType(type)) bodyBuf.append(content);
                            else { thinkBuf.append(content); emitText(os, id, created, modelType, content, "THINK"); }
                        }
                        if (type.length() > 0 && fid > last) last = fid;
                    }
                }
                lastId = last;
            } else if (v instanceof JSONObject) {
                JSONObject resp = ((JSONObject) v).optJSONObject("response");
                handleFragmentsBuf(resp != null ? resp.optJSONArray("fragments") : ((JSONObject) v).optJSONArray("fragments"),
                    fragType, bodyBuf, thinkBuf, lastId);
            } else if (v instanceof String) {
                String str = (String) v;
                String path = o.optString("p", "");
                if (path.length() == 0 || path.endsWith("content")) {
                    int fid = parseFragId(path);
                    String type = fragType.get(Integer.valueOf(fid >= 0 ? fid : lastId));
                    if (type == null) type = fragType.get(Integer.valueOf(lastId));
                    if (str != null && str.length() > 0) {
                        if (isBodyType(type)) bodyBuf.append(str);
                        else { thinkBuf.append(str); emitText(os, id, created, modelType, str, "THINK"); }
                    }
                }
            }
            // 思考实时转发
            if (thinkBuf.length() > 0 && thinkBuf.indexOf("\n", thinkBuf.length() - 1) >= 0) {
                // 先暂存, 每块真实结尾转发
            }
        }
        // 思考实时转发(已攒完, 但工具调用时思考不该发, 普通则应实时, 这里取折中: 先发思考再决定)
        // 判断是否含 CALL
        String bodyTxt = bodyBuf.toString();
        org.json.JSONArray calls = parseMcpCalls(bodyTxt, toolList);
        if (calls == null) {
            // 无工具 -> 发正文(思考已实时转发)
            if (bodyBuf.length() > 0) emitText(os, id, created, modelType, bodyBuf.toString(), "RESPONSE");
            JSONObject finish = new JSONObject();
            emitChunk(os, id, created, modelType, finish, "stop");
        } else {
            // 有工具 -> 发 tool_calls
            emitChunk(os, id, created, modelType, roleDelta(), "");
            for (int i = 0; i < calls.length(); i++) {
                JSONObject tc = calls.optJSONObject(i);
                String cid = tc.optString("id");
                String name = tc.optJSONObject("function").optString("name");
                String args = tc.optJSONObject("function").optString("arguments");
                emitChunk(os, id, created, modelType, new JSONObject().put("tool_calls",
                    new org.json.JSONArray().put(new JSONObject().put("index", i).put("id", cid).put("type", "function")
                        .put("function", new JSONObject().put("name", name).put("arguments", "")))), "");
                emitChunk(os, id, created, modelType, new JSONObject().put("tool_calls",
                    new org.json.JSONArray().put(new JSONObject().put("index", i).put("id", "").put("type", "")
                        .put("function", new JSONObject().put("name", "").put("arguments", args)))), "");
            }
            emitChunk(os, id, created, modelType, new JSONObject(), "tool_calls");
        }
        os.write(("[DONE]\n\n").getBytes("UTF-8"));
        os.flush();
    }

    private JSONObject roleDelta() throws Exception {
        JSONObject d = new JSONObject();
        d.put("role", "assistant");
        return d;
    }

    /** 缓存版 fragment 处理(不直接 emit, 而是写入 buf)。 */
    private void handleFragmentsBuf(org.json.JSONArray arr, java.util.Map<Integer,String> fragType,
            StringBuilder bodyBuf, StringBuilder thinkBuf, int lastId) throws Exception {
        if (arr == null) return;
        int last = lastId;
        for (int i = 0; i < arr.length(); i++) {
            Object it = arr.opt(i);
            if (it instanceof JSONObject) {
                JSONObject f = (JSONObject) it;
                int fid = f.optInt("id", last);
                String type = f.optString("type", "");
                String content = f.optString("content", "");
                if (type.length() > 0) fragType.put(Integer.valueOf(fid), type);
                if (content != null && content.length() > 0) {
                    if (isBodyType(type)) bodyBuf.append(content);
                    else thinkBuf.append(content);
                }
                if (type.length() > 0 && fid > last) last = fid;
            }
        }
    }


    private String completeMcp(String prompt, String toolDefs, String toolRes, String toolList) throws Exception {
        String sid = createSession();
        PowChallenge pc = getPowChallenge();
        long ans = solvePow(pc);
        String sse = chat(sid, prompt, "default", false, ans, pc);
        String[] parts = parseSse(sse);
        String full = (parts[1] != null && parts[1].length() > 0) ? parts[1] : (parts[0] != null ? parts[0] : sse);
        org.json.JSONArray calls = parseMcpCalls(full, toolList);
        String id = "chatcmpl-" + System.currentTimeMillis();
        long created = System.currentTimeMillis() / 1000L;
        JSONObject message = new JSONObject();
        message.put("role", "assistant");
        if (calls != null) {
            message.put("content", JSONObject.NULL);
            message.put("tool_calls", calls);
        } else {
            StringBuilder m = new StringBuilder();
            if (parts[0] != null && parts[0].length() > 0) m.append(parts[0]).append("\n\n");
            m.append(parts[1]);
            message.put("content", m.toString());
        }
        JSONObject choice = new JSONObject();
        choice.put("index", 0); choice.put("message", message); choice.put("finish_reason", calls != null ? "tool_calls" : "stop");
        JSONObject root = new JSONObject();
        root.put("id", id); root.put("object", "chat.completion"); root.put("created", created);
        root.put("model", "default"); root.put("choices", new org.json.JSONArray().put(choice));
        JSONObject usage = new JSONObject();
        usage.put("prompt_tokens", 0); usage.put("completion_tokens", 0); usage.put("total_tokens", 0);
        root.put("usage", usage);
        return root.toString();
    }

    /** 发送一个 SSE chunk。delta 为 delta 对象, finish 为 finish_reason 值(空则不含)。 */
    private void emitChunk(OutputStream os, String id, long created, String modelType, JSONObject delta, String finish) throws Exception {
        JSONObject choice = new JSONObject();
        choice.put("index", 0); choice.put("delta", delta);
        if (finish != null && finish.length() > 0) choice.put("finish_reason", finish);
        JSONObject root = new JSONObject();
        root.put("id", id); root.put("object", "chat.completion.chunk");
        root.put("created", created); root.put("model", modelType);
        root.put("choices", new org.json.JSONArray().put(choice));
        os.write(("data: " + root.toString() + "\n\n").getBytes("UTF-8"));
        os.flush();
    }


    private String extractImageBase64(org.json.JSONArray msgs) {
        if (msgs == null) return null;
        for (int i = 0; i < msgs.length(); i++) {
            Object m = msgs.opt(i);
            if (!(m instanceof JSONObject)) continue;
            Object content = ((JSONObject) m).opt("content");
            if (content instanceof org.json.JSONArray) {
                org.json.JSONArray arr = (org.json.JSONArray) content;
                for (int j = 0; j < arr.length(); j++) {
                    Object it = arr.opt(j);
                    if (it instanceof JSONObject) {
                        String type = ((JSONObject) it).optString("type", "");
                        if ("image_url".equals(type)) {
                            JSONObject iu = ((JSONObject) it).optJSONObject("image_url");
                            if (iu != null) {
                                String url = iu.optString("url", "");
                                if (url.startsWith("data:image")) {
                                    int comma = url.indexOf(',');
                                    return comma > 0 ? url.substring(comma + 1) : url;
                                }
                                // 外部 http 图片 url
                                return url;
                            }
                        }
                    }
                }
            }
        }
        return null;
    }

    private String uploadImage(String data) throws Exception {
        byte[] img;
        try { img = android.util.Base64.decode(data, android.util.Base64.DEFAULT); }
        catch (Exception e) { return null; }
        String boundary = "----DeepSeekGW" + System.currentTimeMillis();
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        bos.write(("--" + boundary + "\r\n"
            + "Content-Disposition: form-data; name=\"file\"; filename=\"img.png\"\r\n"
            + "Content-Type: image/png\r\n\r\n").getBytes("UTF-8"));
        bos.write(img);
        bos.write(("\r\n--" + boundary + "--\r\n").getBytes("UTF-8"));
        byte[] body = bos.toByteArray();

        URL u = new URL(BASE + "/file/upload_file");
        HttpURLConnection c = (HttpURLConnection) u.openConnection();
        c.setRequestMethod("POST");
        c.setConnectTimeout(20000); c.setReadTimeout(60000);
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
        c.setRequestProperty("Authorization", "Bearer " + token);
        c.setRequestProperty("x-client-platform", "android");
        c.setRequestProperty("x-client-version", "2.4.3");
        c.setRequestProperty("x-client-bundle-id", "com.deepseek.chat");
        OutputStream os = c.getOutputStream();
        os.write(body); os.flush(); os.close();
        int code = c.getResponseCode();
        InputStream is = code >= 200 && code < 300 ? c.getInputStream() : c.getErrorStream();
        java.io.ByteArrayOutputStream rb = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[4096]; int n;
        while ((n = is.read(buf)) > 0) rb.write(buf, 0, n);
        is.close();
        String resp = new String(rb.toByteArray(), "UTF-8");
        return findFileId(resp);
    }

    private String findFileId(String resp) {
        if (resp == null) return null;
        String[] keys = new String[]{"file_id", "file_path", "file_name", "id", "path", "url", "file"};
        for (String k : keys) {
            String rk = String.valueOf((char)34) + k + String.valueOf((char)34);
            int idx = resp.indexOf(rk);
            if (idx >= 0) {
                // 取后面引号内的值
                int q1 = resp.indexOf('"', idx + rk.length());
                int q2 = q1 >= 0 ? resp.indexOf('"', q1 + 1) : -1;
                if (q2 > q1) {
                    String val = resp.substring(q1 + 1, q2);
                    if (val.length() > 0 && val.length() < 300) return val;
                }
            }
        }
        return null;
    }

    /** 从 OpenAI 请求体提取 tools(MCP 工具) 摘要文本。 */
    private String extractToolPrompt(JSONObject req) {
        org.json.JSONArray tools = req.optJSONArray("tools");
        if (tools == null || tools.length() == 0) return "";
        StringBuilder sb = new StringBuilder();
        sb.append("\n\n===== 可用工具列表(MCP) =====\n");
        sb.append("当需要调用工具获取数据、访问网页、执行动作时，请使用工具。\n");
        sb.append("收到工具结果后，请基于结果继续回答。\n");
        sb.append("如需调用工具，请在你的回答结尾只输出一行：\n");
        sb.append("<<<CALL_TOOL>>>\n{\"tool\":\"工具名\",\"args\":{...}}\n");
        sb.append("(args 的字段按工具定义填入。若不需要调用工具，则不要输出这一行。)\n");
        for (int i = 0; i < tools.length(); i++) {
            JSONObject t = tools.optJSONObject(i);
            if (t == null) continue;
            JSONObject fn = t.optJSONObject("function");
            JSONObject core = fn != null ? fn : t;
            String name = core.optString("name", "");
            String desc = core.optString("description", "");
            JSONObject params = core.optJSONObject("parameters");
            sb.append("- ").append(name);
            if (desc.length() > 0) sb.append(": ").append(desc);
            if (params != null) sb.append("  参数: ").append(params.toString());
            sb.append("\n");
        }
        sb.append("\n===== 工具列表结束 =====\n");
        return sb.toString();
    }

    /** 从 DeepSeek 返回文本里解析 tool 调用指令, 生成 OpenAI tool_calls JSON(数组), 无则 null。 */
    private org.json.JSONArray parseToolCalls(String text) {
        if (text == null) return null;
        int up = text.indexOf("<<<CALL_TOOL>>>");
        if (up < 0) return null;
        String after = text.substring(up + "<<<CALL_TOOL>>>".length());
        int bs = after.indexOf('{');
        int be = after.lastIndexOf('}');
        if (bs < 0 || be < bs) return null;
        String json = after.substring(bs, be + 1);
        org.json.JSONArray out = new org.json.JSONArray();
        try {
            JSONObject obj = new JSONObject(json);
            String id = "call_" + System.currentTimeMillis();
            JSONObject fn = new JSONObject();
            fn.put("name", obj.optString("tool", ""));
            fn.put("arguments", obj.optJSONObject("args") != null ? obj.optJSONObject("args").toString() : "{}");
            JSONObject call = new JSONObject();
            call.put("id", id); call.put("type", "function"); call.put("function", fn);
            out.put(call);
        } catch (Exception e) { return null; }
        return out;
    }

    /** 从消息里提取文本(处理 system + user), 拼成 prompt, 尊重系统提示词。 */
    private String buildPrompt(org.json.JSONArray msgs) throws Exception {
        StringBuilder sb = new StringBuilder();
        if (msgs != null) {
            for (int i = 0; i < msgs.length(); i++) {
                JSONObject m = msgs.optJSONObject(i);
                if (m == null) continue;
                String role = m.optString("role", "");
                String content = msgContentText(m);
                if ("system".equals(role) && content.length() > 0) {
                    String sys = content.replaceAll("(?i)\\bFINISHED\\b", "");
                    sys = sys.replaceAll("(?i)\\bFINISH\\b", "");
                    sb.append(sys).append("\n\n");
                }
                if ("user".equals(role)) sb.append("用户：").append(content).append("\n\n");
                else if ("assistant".equals(role)) sb.append("助手：").append(content).append("\n\n");
            }
        }
        return sb.toString().trim();
    }

    private String firstUserKey(org.json.JSONArray msgs) {
        if (msgs == null) return null;
        for (int i = 0; i < msgs.length(); i++) {
            JSONObject m = msgs.optJSONObject(i);
            if (m == null) continue;
            if ("user".equals(m.optString("role"))) {
                String t = msgContentText(m);
                if (t != null && t.length() > 0) return Integer.toHexString(Math.abs(t.hashCode()));
            }
        }
        return null;
    }

    private String msgContentText(JSONObject msg) {
        Object c = msg.opt("content");
        if (c == null) return "";
        if (c instanceof String) return (String) c;
        if (c instanceof org.json.JSONArray) {
            StringBuilder sb = new StringBuilder();
            org.json.JSONArray arr = (org.json.JSONArray) c;
            for (int i = 0; i < arr.length(); i++) {
                Object it = arr.opt(i);
                if (it instanceof JSONObject) {
                    JSONObject p = (JSONObject) it;
                    if ("text".equals(p.optString("type"))) sb.append(p.optString("text"));
                }
            }
            return sb.toString();
        }
        return "";
    }

    /**
     * OpenAI 兼容流式入口: 发送 SSE 给 os。读 DeepSeek SSE 逐行转发, 思考/回答实时到达。
     */
    public void streamOpenAi(OutputStream os, String body) throws Exception {
        JSONObject req = new JSONObject(body);
        String model = req.optString("model", "快速");
        android.util.Log.d("DSGW", "streamOpenAi model=" + model);
        String modelType = mapModelType(model);
        org.json.JSONArray msgs = req.optJSONArray("messages");
        String prompt = buildPrompt(msgs);
        String toolList = buildToolListFromReq(req);
        LocalServer.sendSseHead(os);
        if (token == null || token.length() == 0) {
            emitText(os, "chatcmpl-1", System.currentTimeMillis() / 1000L, modelType, "请先登录获取token", "content");
            LocalServer.sendSseDone(os);
            return;
        }
        String toolDefs = extractToolDefs(msgs);
        String toolRes = extractToolResults(msgs);
        // 仅当 RikkaHub 真正启用了 MCP(顶层 tools 非空) 或正在执行工具回传(toolRes) 时才走 MCP 桥接
        boolean hasTools = req.optJSONArray("tools") != null && req.optJSONArray("tools").length() > 0;
        if (toolRes != null || hasTools) {
            learnFromToolResults(toolRes);
            prompt = buildToolPrompt(prompt, toolDefs, toolRes, toolList);
            streamMcp(os, prompt, modelType, toolDefs, toolList);
            return;
        }
        if ("hybrid".equals(modelType)) { streamHybrid(os, prompt, msgs); return; }
        String id = "chatcmpl-" + System.currentTimeMillis();
        long created = System.currentTimeMillis() / 1000L;
        emitText(os, id, created, modelType, "我先理解你的问题，理清任务目标与约束，判断是否需要联网搜索或调用工具，再给出严谨、结构化、可执行的回答。", "reasoning_content");
        streamDeepSeek(os, null, id, created, modelType, prompt, true, firstUserKey(msgs));
    }

    /** 读 DeepSeek 的 completion SSE, 逐行转发为 OpenAI chunk。sid 为 null 则新建会话。 */
    private void streamDeepSeek(OutputStream os, String sidArg, String id, long created, String modelType,
            String prompt, boolean search, String ctxKey) throws Exception {
        // 上下文: 按 ctxKey(首条 user 消息) 隔离不同对话
        String sid;
        Object parentId;
        if (sidArg != null) {
            sid = sidArg;
            Long p = ctxParent != null && ctxKey != null ? ctxParent.get(ctxKey) : null;
            parentId = (p != null && p.longValue() > 0) ? p : null;
        } else {
            if (ctxKey == null) ctxKey = lastSessionKey != null ? lastSessionKey : "_default";
            String cached = ctxSession.get(ctxKey);
            if (cached != null) {
                sid = cached;
                Long p = (Long) ctxParent.get(ctxKey);
                parentId = (p != null && p.longValue() > 0) ? p : null;
            } else {
                sid = createSession();
                ctxSession.put(ctxKey, sid);
                parentId = null;
            }
            lastSessionKey = ctxKey;
        }
        dbg("[ctx] key=" + ctxKey + " sid=" + sid + " parent=" + (parentId==null?"null":parentId));
        android.util.Log.d("DSGW", "streamDeepSeek ctxKey=" + ctxKey + " sid=" + sid + " parent=" + (parentId==null?"null":parentId));
        PowChallenge pc = getPowChallenge();
        long ans = solvePow(pc);
        JSONObject pow = new JSONObject();
        pow.put("algorithm", pc.algorithm); pow.put("challenge", pc.challenge);
        pow.put("salt", pc.salt); pow.put("signature", pc.signature);
        pow.put("answer", ans); pow.put("target_path", pc.target_path);
        String powB64 = Base64.encodeToString(pow.toString().getBytes("UTF-8"), Base64.NO_WRAP);
        JSONObject bodyObj = new JSONObject();
        bodyObj.put("chat_session_id", sid);
        bodyObj.put("parent_message_id", parentId != null ? parentId : JSONObject.NULL);
        bodyObj.put("prompt", prompt);
        bodyObj.put("ref_file_ids", new org.json.JSONArray());
        bodyObj.put("thinking_enabled", true);
        bodyObj.put("search_enabled", search);
        bodyObj.put("audio_id", JSONObject.NULL);
        bodyObj.put("preempt", false);
        bodyObj.put("model_type", modelType);
        bodyObj.put("action", JSONObject.NULL);

        java.util.Map<String,String> h = headers(false, token, "x-ds-pow-response", powB64);
        URL u = new URL(BASE + "/chat/completion");
        HttpURLConnection c = (HttpURLConnection) u.openConnection();
        c.setRequestMethod("POST");
        c.setConnectTimeout(20000); c.setReadTimeout(300000);
        c.setDoOutput(true);
        for (java.util.Map.Entry<String,String> e : h.entrySet()) c.setRequestProperty(e.getKey(), e.getValue());
        OutputStream pos = c.getOutputStream();
        pos.write(bodyObj.toString().getBytes("UTF-8")); pos.flush(); pos.close();

        InputStream is = c.getInputStream();
        BufferedReader r = new BufferedReader(new InputStreamReader(is, "UTF-8"));
        java.util.Map<Integer,String> fragType = new java.util.HashMap<Integer,String>();
        int lastId = -1;
        String line;
        while ((line = r.readLine()) != null) {
            if (!line.startsWith("data: ")) continue;
            String payload = line.substring(6).trim();
            JSONObject o;
            try { o = new JSONObject(payload); } catch (Exception e) { continue; }
            // 抓包确认: 顶层 request_message_id / response_message_id
            // response_message_id 即下一轮的 parent_message_id
            if (o.has("response_message_id")) {
                long rm = o.optLong("response_message_id", -1);
                if (rm > 0) {
                    String ck = lastSessionKey != null ? lastSessionKey : ctxKey;
                    if (ck != null) {
                        ctxParent.put(ck, Long.valueOf(rm));
                        dbg("[parent] 捕获 response_message_id=" + rm + " -> key=" + ck);
                    }
                }
            }
            Object v = o.opt("v");
            if (v instanceof org.json.JSONArray) {
                org.json.JSONArray arr = (org.json.JSONArray) v;
                int last = lastId;
                for (int i = 0; i < arr.length(); i++) {
                    Object it = arr.opt(i);
                    if (it instanceof JSONObject) {
                        JSONObject f = (JSONObject) it;
                        int fid = f.optInt("id", last);
                        String type = f.optString("type", "");
                        String content = f.optString("content", "");
                        if (type.length() > 0) fragType.put(Integer.valueOf(fid), type);
                        if (content != null && content.length() > 0) emitText(os, id, created, modelType, content, type);
                        if (type.length() > 0 && fid > last) last = fid;
                    }
                }
                lastId = last;
            } else if (v instanceof JSONObject) {
                JSONObject resp = ((JSONObject) v).optJSONObject("response");
                handleFragmentsStream(resp != null ? resp.optJSONArray("fragments") : ((JSONObject) v).optJSONArray("fragments"),
                    fragType, os, id, created, modelType, lastId);
            } else if (v instanceof String) {
                String str = (String) v;
                String path = o.optString("p", "");
                if (path.length() == 0 || path.endsWith("content")) {
                    int fid = parseFragId(path);
                    String type = fragType.get(Integer.valueOf(fid >= 0 ? fid : lastId));
                    if (type == null) type = fragType.get(Integer.valueOf(lastId));
                    if (str != null && str.length() > 0) emitText(os, id, created, modelType, str, type);
                }
            }
        }
        LocalServer.sendSseDone(os);
    }

    private void handleFragmentsStream(org.json.JSONArray arr, java.util.Map<Integer,String> fragType,
            OutputStream os, String id, long created, String modelType, int lastId) throws Exception {
        if (arr == null) return;
        int last = lastId;
        for (int i = 0; i < arr.length(); i++) {
            Object it = arr.opt(i);
            if (it instanceof JSONObject) {
                JSONObject f = (JSONObject) it;
                int fid = f.optInt("id", last);
                String type = f.optString("type", "");
                String content = f.optString("content", "");
                if (type.length() > 0) fragType.put(Integer.valueOf(fid), type);
                if (content != null && content.length() > 0) emitText(os, id, created, modelType, content, type);
                if (type.length() > 0 && fid > last) last = fid;
            }
        }
    }

    /** 发一条 OpenAI chunk。type 为 THINK 走 reasoning_content, 否则走 content。 */
    /** 从 OpenAI 请求体顶层 tools 数组提取工具清单(注入提示词, 让模型知道有 MCP 工具)。 */
    private static String buildToolListFromReq(JSONObject req) {
        org.json.JSONArray tools = req.optJSONArray("tools");
        if (tools == null || tools.length() == 0) return "";
        StringBuilder sb = new StringBuilder();
        sb.append("以下是可用的工具(MCP)清单，共有 ").append(tools.length()).append(" 个：\n");
        sb.append("当用户请求需要访问网页、读取数据、执行动作时，请从下面选择工具来完成任务。\n");
        sb.append("你无法直接执行工具，但要在回答中明确说明你准备调用哪个工具、为什么。\n");
        StringBuilder names = new StringBuilder(); int count = 0;
        for (int i = 0; i < tools.length(); i++) {
            JSONObject t = tools.optJSONObject(i);
            if (t == null) continue;
            JSONObject fn = t.optJSONObject("function");
            JSONObject core = fn != null ? fn : t;
            String name = core.optString("name", "");
            String desc = core.optString("description", "");
            if (name.length() > 0) { sb.append("- ").append(name).append(": ").append(desc).append("\n"); if (count<5) names.append(count>0?",":"").append(name); count++; }
        }
        dbg("[mcp] tools(" + tools.length() + "): " + names.toString() + (tools.length()>5?"...":""));
        return sb.toString();
    }

    private static String stripFinished(String t) {
        if (t == null) return "";
        String r = t;
        // 去掉独立成词/成行的 FINISHED
        r = r.replaceAll("(?i)\\bFINISHED\\b", "");
        r = r.replaceAll("(?i)\\bFINISH\\b", "");
        r = r.replaceAll("\\n{2,}", "\n");
        return r.trim();
    }

    private static boolean isBodyType(String type) {
        if (type == null) return false;
        if (type.length() == 0) return true;
        String t = type.toUpperCase();
        if (t.equals("CONTENT") || t.equals("TEXT") || t.equals("RESPONSE")
                || t.equals("ANSWER") || t.equals("MARKDOWN") || t.equals("DONE")
                || t.equals("FINAL") || t.equals("NORMAL")) return true;
        // 明确非正文 -> 思考/工具
        if (t.equals("THINK") || t.equals("THINKING") || t.equals("SEARCH")
                || t.equals("TOOL") || t.equals("TOOL_FIND") || t.equals("TOOL_OPEN")
                || t.equals("SUMMARY") || t.equals("SIGNATURE")) return false;
        return false; // 未知 type 一律当思考, 避免串正文
    }

    private void emitText(OutputStream os, String id, long created, String modelType, String text, String type) throws Exception {
        if (text == null || text.length() == 0) return;
        boolean think = !isBodyType(type);
        JSONObject delta = new JSONObject();
        if (think) {
            delta.put("role", "assistant");
            delta.put("reasoning_content", text);
            // RikkaHub: REASONING_DETAIL_DELTA_FIELDS = {data, signature, text, summary}
            delta.put("data", text);
            delta.put("text", text);
            delta.put("summary", text);
        }
        else {
            String t = stripFinished(text);
            delta.put("content", t);
        }
        JSONObject choice = new JSONObject();
        choice.put("index", 0); choice.put("delta", delta); choice.put("finish_reason", JSONObject.NULL);
        JSONObject root = new JSONObject();
        root.put("id", id); root.put("object", "chat.completion.chunk");
        root.put("created", created); root.put("model", modelType);
        root.put("choices", new org.json.JSONArray().put(choice));
        os.write(("data: " + root.toString() + "\n\n").getBytes("UTF-8"));
        os.flush();
    }

    /** 混合: 先搜索(展示进度), 再专家流式思考。 */
    private void streamHybrid(OutputStream os, String prompt, org.json.JSONArray msgs) throws Exception {
        String id = "chatcmpl-" + System.currentTimeMillis();
        long created = System.currentTimeMillis() / 1000L;
        String ctxKey = firstUserKey(msgs);
        if (ctxKey == null) ctxKey = lastSessionKey != null ? lastSessionKey : "_default";
        String sid = ctxSession.get(ctxKey);
        if (sid == null) { sid = createSession(); ctxSession.put(ctxKey, sid); }
        else { lastSessionKey = ctxKey; }
        String visionNote = "";
        String img = extractImageBase64(msgs);
        if (img != null && img.length() > 0) {
            try {
                String fid = uploadImage(img);
                if (fid != null) {
                    String[] v = completion(sid, "请描述这张图片的内容，识别其中的文字、物体、场景，越详细越好。", "vision", false);
                    visionNote = "\n\n用户上传图片, 识别结果：\n" + trimLong(v[1], 2000);
                }
            } catch (Exception e) { }
        }
        emitText(os, id, created, "expert", "正在联网搜索并深度思考…", "reasoning_content");
        String[] s1 = completion(sid, prompt, "default", true);
        String search = (s1[1] != null && s1[1].length() > 0) ? s1[1] : (s1[0] != null ? s1[0] : "");
        String expertPrompt = "用户问题：\n" + prompt + visionNote
            + "\n\n以下是用联网搜索获取到的资料：\n" + trimLong(search, 4000)
            + "\n\n请基于以上搜索资料" + (visionNote.length() > 0 ? "与图片识别结果" : "")
            + "进行深度思考，给出最终严谨、条理清晰、有依据的回答。";
        streamDeepSeek(os, sid, id, created, "expert", expertPrompt, false, ctxKey);
    }

    private String buildOpenAiJson(String modelType, String thinkTxt, String answerTxt) throws Exception {
        JSONObject out = new JSONObject();
        out.put("id", "chatcmpl-" + System.currentTimeMillis());
        out.put("object", "chat.completion");
        out.put("created", System.currentTimeMillis() / 1000L);
        out.put("model", modelType);
        JSONObject msg = new JSONObject();
        msg.put("role", "assistant");
        msg.put("content", stripFinished(answerTxt));
        if (thinkTxt.length() > 0) msg.put("reasoning_content", stripFinished(thinkTxt));
        JSONObject choice = new JSONObject();
        choice.put("index", 0);
        choice.put("message", msg);
        choice.put("finish_reason", "stop");
        out.put("choices", new org.json.JSONArray().put(choice));
        JSONObject usage = new JSONObject();
        usage.put("prompt_tokens", 0); usage.put("completion_tokens", 0); usage.put("total_tokens", 0);
        out.put("usage", usage);
        return out.toString();
    }

    private String buildOpenAiStream(String modelType, String thinkTxt, String answerTxt) throws Exception {
        StringBuilder sb = new StringBuilder();
        String id = "chatcmpl-" + System.currentTimeMillis();
        long created = System.currentTimeMillis() / 1000L;
        // 思考增量
        int step = 24;
        for (int i = 0; i < thinkTxt.length(); i += step) {
            String seg = thinkTxt.substring(i, Math.min(i + step, thinkTxt.length()));
            streamChunk(sb, id, created, modelType, "reasoning_content", seg, false);
        }
        // 回答增量
        for (int i = 0; i < answerTxt.length(); i += step) {
            String seg = answerTxt.substring(i, Math.min(i + step, answerTxt.length()));
            streamChunk(sb, id, created, modelType, "content", seg, false);
        }
        // 结束
        streamChunk(sb, id, created, modelType, "", "", true);
        sb.append("data: [DONE]\n\n");
        return sb.toString();
    }

    private void streamChunk(StringBuilder sb, String id, long created, String modelType,
            String field, String value, boolean finish) throws Exception {
        JSONObject delta = new JSONObject();
        if (finish) { delta.put("role", "assistant"); }
        else if ("content".equals(field)) delta.put("content", value);
        else if ("reasoning_content".equals(field)) {
            delta.put("role", "assistant");
            delta.put("reasoning_content", value);
        }
        JSONObject choice = new JSONObject();
        choice.put("index", 0);
        choice.put("delta", delta);
        choice.put("finish_reason", finish ? "stop" : JSONObject.NULL);
        JSONObject root = new JSONObject();
        root.put("id", id);
        root.put("object", "chat.completion.chunk");
        root.put("created", created);
        root.put("model", modelType);
        root.put("choices", new org.json.JSONArray().put(choice));
        sb.append("data: ").append(root.toString()).append("\n\n");
    }

    public String openAiModels() {
        return "{\"object\":\"list\",\"data\":["
            + "{\"id\":\"快速\",\"object\":\"model\",\"owned_by\":\"deepseek\"},"
            + "{\"id\":\"专家深度\",\"object\":\"model\",\"owned_by\":\"deepseek\"},"
            + "{\"id\":\"识图\",\"object\":\"model\",\"owned_by\":\"deepseek\"},"
            + "{\"id\":\"混合\",\"object\":\"model\",\"owned_by\":\"deepseek\"}]}";
    }

    /** 中文模型名 -> DeepSeek model_type。 */
    private static String mapModelType(String id) {
        if (id == null) return "default";
        if (id.contains("专家深度") || id.contains("expert") || id.contains("reasoner")) return "expert";
        if (id.contains("识图") || id.contains("vision")) return "vision";
        if (id.contains("混合") || id.contains("hybrid")) return "hybrid";
        return "default";
    }

    private String openAiError(String msg) {
        return "{\"error\":{\"message\":\"" + msg.replace("\"", "'") + "\",\"type\":\"invalid_request_error\"}}";
    }

    // ---- HTTP 基础 ----
    private static java.util.Map<String,String> headers(boolean json, String token, String extraKey, String extraVal) {
        java.util.Map<String,String> h = new java.util.HashMap<String,String>();
        h.put("x-client-platform", "android");
        h.put("x-client-version", "2.4.3");
        h.put("x-client-locale", "zh_CN");
        h.put("x-client-bundle-id", "com.deepseek.chat");
        h.put("x-client-timezone-offset", "28800");
        h.put("User-Agent", "DeepSeek/2.4.3 Android/30");
        h.put("Accept", json ? "application/json" : "text/event-stream");
        h.put("Content-Type", "application/json"); if (json) { h.put("Accept-Charset", "UTF-8"); }
        if (token != null) h.put("Authorization", "Bearer " + token);
        if (extraKey != null) h.put(extraKey, extraVal);
        return h;
    }

    private static String http(String method, String path, String body, java.util.Map<String,String> h) throws Exception {
        URL u = new URL(BASE + path);
        HttpURLConnection c = (HttpURLConnection) u.openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(20000);
        c.setReadTimeout(180000);
        c.setDoInput(true);
        if (body != null) c.setDoOutput(true);
        for (java.util.Map.Entry<String,String> e : h.entrySet()) c.setRequestProperty(e.getKey(), e.getValue());
        if (body != null) {
            OutputStream os = c.getOutputStream();
            os.write(body.getBytes("UTF-8"));
            os.flush(); os.close();
        }
        int code = c.getResponseCode();
        InputStream is = code >= 200 && code < 300 ? c.getInputStream() : c.getErrorStream();
        BufferedReader r = new BufferedReader(new InputStreamReader(is, "UTF-8"));
        StringBuilder sb = new StringBuilder();
        String line;
        while ((line = r.readLine()) != null) { sb.append(line); sb.append('\n'); }
        r.close();
        return sb.toString();
    }

    // ---- API 调用 ----
    public String createSession() throws Exception {
        JSONObject o = new JSONObject(http("POST", "/chat_session/create", "{}", headers(true, token, null, null)));
        return o.getJSONObject("data").getJSONObject("biz_data").getJSONObject("chat_session").getString("id");
    }

    public static class PowChallenge {
        public String algorithm, challenge, salt, signature, target_path;
        public int difficulty;
        public long expire_at, expire_after;
    }

    public PowChallenge getPowChallenge() throws Exception {
        JSONObject o = new JSONObject(http("POST", "/chat/create_pow_challenge",
                "{\"target_path\":\"/api/v0/chat/completion\"}", headers(true, token, null, null)));
        JSONObject ch = o.getJSONObject("data").getJSONObject("biz_data").getJSONObject("challenge");
        PowChallenge pc = new PowChallenge();
        pc.algorithm = ch.getString("algorithm");
        pc.challenge = ch.getString("challenge");
        pc.salt = ch.getString("salt");
        pc.signature = ch.getString("signature");
        pc.target_path = ch.optString("target_path", "/api/v0/chat/completion");
        pc.difficulty = ch.optInt("difficulty", 0);
        pc.expire_at = ch.optLong("expire_at", 0L);
        pc.expire_after = ch.optLong("expire_after", 0L);
        return pc;
    }

    /** 用 librscrypto.so 算 PoW，返回 answer(long)。 */
    public long solvePow(PowChallenge pc) {
        // 反编译自 Lu80->x: a = salt + "_" + expire_at + "_" ; b = challenge ; seed = difficulty
        String a = pc.salt + "_" + pc.expire_at + "_";
        String b = pc.challenge;
        long seed = pc.difficulty;
        return PowCalculator.get().a(seed, a, b);
    }

    /** 发起联网搜索对话，返回完整 SSE 文本。 */
    public String chat(String sessionId, String prompt, String model, boolean search, long powAns, PowChallenge pc) throws Exception {
        return chatRef(sessionId, prompt, model, search, new org.json.JSONArray(), powAns, pc);
    }

    public String chatRef(String sessionId, String prompt, String model, boolean search,
            org.json.JSONArray refFileIds, long powAns, PowChallenge pc) throws Exception {
        JSONObject pow = new JSONObject();
        pow.put("algorithm", pc.algorithm);
        pow.put("challenge", pc.challenge);
        pow.put("salt", pc.salt);
        pow.put("signature", pc.signature);
        pow.put("answer", powAns);
        pow.put("target_path", pc.target_path);
        String powB64 = Base64.encodeToString(pow.toString().getBytes("UTF-8"), Base64.NO_WRAP);

        JSONObject body = new JSONObject();
        body.put("chat_session_id", sessionId);
        body.put("parent_message_id", JSONObject.NULL);
        body.put("prompt", prompt);
        body.put("ref_file_ids", refFileIds);
        body.put("thinking_enabled", true);
        body.put("search_enabled", search);
        body.put("audio_id", JSONObject.NULL);
        body.put("preempt", false);
        body.put("model_type", model);
        body.put("action", JSONObject.NULL);

        java.util.Map<String,String> h = headers(false, token, "x-ds-pow-response", powB64);
        return http("POST", "/chat/completion", body.toString(), h);
    }

    /** 从 SSE 解析出 [思考内容, 回答内容]（按片段 type: THINK / RESPONSE 分流）。 */
    public static String[] parseSse(String sse) {
        StringBuilder think = new StringBuilder();
        StringBuilder ans = new StringBuilder();
        java.util.Map<Integer,String> fragType = new java.util.HashMap<Integer,String>();
        int lastId = -1;
        String[] lines = sse.split("\n");
        for (String line : lines) {
            if (!line.startsWith("data: ")) continue;
            String payload = line.substring(6).trim();
            JSONObject o;
            try { o = new JSONObject(payload); } catch (Exception e) { continue; }
            Object v = o.opt("v");
            int[] lastRef = new int[]{lastId};
            if (v instanceof JSONObject) {
                JSONObject resp = ((JSONObject) v).optJSONObject("response");
                if (resp != null) lastId = handleFragments(resp.optJSONArray("fragments"), fragType, think, ans, lastRef);
                else lastId = handleFragments(((JSONObject) v).optJSONArray("fragments"), fragType, think, ans, lastRef);
            } else if (v instanceof org.json.JSONArray) {
                lastId = handleFragments((org.json.JSONArray) v, fragType, think, ans, lastRef);
            } else if (v instanceof String) {
                String str = (String) v;
                String path = o.optString("p", "");
                int id = parseFragId(path);
                String type = fragType.get(id >= 0 ? Integer.valueOf(id) : Integer.valueOf(lastId));
                if (type == null) type = fragType.get(Integer.valueOf(lastId));
                if ("THINK".equals(type)) think.append(str);
                else ans.append(str);
            }
        }
        return new String[]{think.toString(), ans.toString()};
    }

    private static int handleFragments(org.json.JSONArray arr, java.util.Map<Integer,String> fragType,
        StringBuilder think, StringBuilder ans, int[] lastRef) {
        if (arr == null) return lastRef[0];
        int last = lastRef[0];
        for (int i = 0; i < arr.length(); i++) {
            Object it = arr.opt(i);
            if (it instanceof JSONObject) {
                JSONObject f = (JSONObject) it;
                int id = f.optInt("id", last);
                String type = f.optString("type", "");
                String content = f.optString("content", "");
                if (type.length() > 0) fragType.put(Integer.valueOf(id), type);
                if (content != null && content.length() > 0) {
                    if ("THINK".equals(type)) think.append(content);
                    else ans.append(content);
                }
                if (type.length() > 0 && id > last) last = id;
            }
        }
        return last;
    }

    private static int parseFragId(String path) {
        // response/fragments/<id>/content 或 response/fragments/-1/content
        if (path == null || path.indexOf("/fragments") < 0) return -1;
        String[] seg = path.split("/");
        // 找 fragments 后面那一节
        for (int i = 0; i < seg.length; i++) {
            if ("fragments".equals(seg[i]) && i + 1 < seg.length) {
                try { return Integer.parseInt(seg[i + 1]); } catch (Exception e) { return -1; }
            }
        }
        return -1;
    }


}
