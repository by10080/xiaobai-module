package com.xiaobai.quiz;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 职责：题库文件解析（纯 Java，只用 java.util.zip 与正则，不引第三方库）。
 *   支持 .json / .csv / .tsv / .txt / .xlsx / .docx，统一产出 List&lt;BankQuestion&gt;。
 *   去重：导入时按「题干归一化」去重（保留先出现的那条）。
 *   单文件上限 32MB（MAX_FILE_BYTES）。
 *
 * 各格式约定（README 有同一张表）：
 *   json  : [{ "stem": "...", "options": ["A. xx","B. xx"], "answer": "A", "type": "single" }]
 *           或 {"items":[...]} / {"questions":[...]}
 *   csv   : 表头含 题干/选项A..E/答案/题型（列名容错，大小写与全角均可）
 *   tsv   : 同上，制表符分隔
 *   txt   : 每行 「题干|答案」；选择题 「题干|A.xx B.xx C.xx|A」（| 或 \t 都认）
 *           也支持多行块：题干一行 + 选项各一行 + 「答案：X」一行
 *   xlsx  : ZipInputStream 读 xl/sharedStrings.xml 与 xl/worksheets/sheet1.xml，只认简单表格
 *   docx  : ZipInputStream 读 word/document.xml 的段落文本，按 txt 多行块规则解析
 */
final class BankParser {

    /** 单文件上限 32MB。 */
    static final int MAX_FILE_BYTES = 32 * 1024 * 1024;
    /** .docx 逐段解析时，一条题干最长接受多少字符（超过就丢弃，防止把整篇正文当题干）。 */
    static final int MAX_STEM_LEN = 600;

    private static final Pattern P_ROW = Pattern.compile("<row(?:\\s[^>]*)?>(.*?)</row>", Pattern.DOTALL);
    private static final Pattern P_CELL = Pattern.compile("<c(\\s[^>]*)?(?:/>|>(.*?)</c>)", Pattern.DOTALL);
    private static final Pattern P_SI = Pattern.compile("<si(?:\\s[^>]*)?>(.*?)</si>", Pattern.DOTALL);
    private static final Pattern P_T = Pattern.compile("<t(?:\\s[^>]*)?>(.*?)</t>", Pattern.DOTALL);
    private static final Pattern P_PAR = Pattern.compile("<w:p(?:\\s[^>]*)?>(.*?)</w:p>", Pattern.DOTALL);
    private static final Pattern P_WT = Pattern.compile("<w:t(?:\\s[^>]*)?>(.*?)</w:t>", Pattern.DOTALL);
    private static final Pattern P_OPT_LINE =
            Pattern.compile("^\\s*[\\(（]?([A-Ha-h])[\\)）\\.、．:：]\\s*(.*)$");
    private static final Pattern P_ANS_LINE = Pattern.compile("^\\s*(答案|正确答案|answer|key)\\s*[:：]?\\s*(.*)$",
            Pattern.CASE_INSENSITIVE);

    private BankParser() {
    }

    // ==================== 入口 ====================

    static List<BankQuestion> parse(String fileName, byte[] data) throws Exception {
        if (data == null || data.length == 0) {
            throw new IllegalArgumentException("文件是空的");
        }
        if (data.length > MAX_FILE_BYTES) {
            throw new IllegalArgumentException("文件超过 32MB 上限（" + (data.length / 1048576) + "MB）");
        }
        String lower = fileName == null ? "" : fileName.trim().toLowerCase(Locale.ROOT);
        List<BankQuestion> out;
        if (lower.endsWith(".json")) {
            out = parseJson(new String(data, StandardCharsets.UTF_8));
        } else if (lower.endsWith(".csv")) {
            out = parseSeparated(new String(data, StandardCharsets.UTF_8), ',');
        } else if (lower.endsWith(".tsv")) {
            out = parseSeparated(new String(data, StandardCharsets.UTF_8), '\t');
        } else if (lower.endsWith(".txt")) {
            out = parseLines(new String(data, StandardCharsets.UTF_8));
        } else if (lower.endsWith(".xlsx")) {
            out = parseXlsx(data);
        } else if (lower.endsWith(".docx")) {
            out = parseDocx(data);
        } else {
            out = sniff(fileName, data);
        }
        return dedup(out);
    }

    /** 认不出扩展名时按内容嗅探：PK 头 → xlsx/docx；{ 或 [ → json；否则按 txt 尝试。 */
    private static List<BankQuestion> sniff(String fileName, byte[] data) throws Exception {
        if (data.length > 2 && data[0] == 'P' && data[1] == 'K') {
            try {
                return parseXlsx(data);
            } catch (Throwable ignored) {
                return parseDocx(data);
            }
        }
        String text = new String(data, StandardCharsets.UTF_8).trim();
        if (text.startsWith("[") || text.startsWith("{")) {
            return parseJson(text);
        }
        if (text.indexOf('\t') >= 0 && countLines(text) > 1 && looksLikeHeader(text)) {
            return parseSeparated(text, '\t');
        }
        if (looksLikeHeader(text) && text.indexOf(',') >= 0) {
            return parseSeparated(text, ',');
        }
        return parseLines(text);
    }

    private static int countLines(String s) {
        int n = 1;
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) == '\n') {
                n++;
            }
        }
        return n;
    }

    private static boolean looksLikeHeader(String text) {
        String head = text.length() > 400 ? text.substring(0, 400) : text;
        return head.contains("题干") || head.contains("题目") || head.contains("答案")
                || head.toLowerCase(Locale.ROOT).contains("stem")
                || head.toLowerCase(Locale.ROOT).contains("answer");
    }

    // ==================== JSON ====================

    static List<BankQuestion> parseJson(String text) throws Exception {
        Object root = MiniJson.parse(text);
        if (root == null) {
            throw new IllegalArgumentException("JSON 解析失败：文件内容不是合法 JSON");
        }
        List<Object> arr = MiniJson.asList(root);
        if (arr == null) {
            Map<String, Object> m = MiniJson.asMap(root);
            if (m == null) {
                throw new IllegalArgumentException("JSON 顶层既不是数组也不是对象");
            }
            arr = MiniJson.asList(m.get("items"));
            if (arr == null) {
                arr = MiniJson.asList(m.get("questions"));
            }
            if (arr == null) {
                arr = MiniJson.asList(m.get("items2"));
            }
            if (arr == null) {
                throw new IllegalArgumentException("JSON 对象里没有 items / questions 数组");
            }
        }
        List<BankQuestion> out = new ArrayList<BankQuestion>();
        for (int i = 0; i < arr.size(); i++) {
            BankQuestion q = BankQuestion.fromMap(MiniJson.asMap(arr.get(i)));
            if (q != null) {
                out.add(q);
            }
        }
        return out;
    }

    // ==================== CSV / TSV ====================

    static List<BankQuestion> parseSeparated(String text, char delim) {
        List<List<String>> rows = splitSeparated(text, delim);
        return rowsToQuestions(rows);
    }

    /** RFC4180 风格：双引号包裹、"" 转义、引号内允许分隔符与换行。 */
    static List<List<String>> splitSeparated(String text, char delim) {
        List<List<String>> rows = new ArrayList<List<String>>();
        if (text == null) {
            return rows;
        }
        String t = text;
        if (t.length() > 0 && t.charAt(0) == '\uFEFF') {
            t = t.substring(1);
        }
        List<String> row = new ArrayList<String>();
        StringBuilder cell = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (quoted) {
                if (c == '"') {
                    if (i + 1 < t.length() && t.charAt(i + 1) == '"') {
                        cell.append('"');
                        i++;
                    } else {
                        quoted = false;
                    }
                } else {
                    cell.append(c);
                }
                continue;
            }
            if (c == '"' && cell.length() == 0) {
                quoted = true;
            } else if (c == delim) {
                row.add(cell.toString().trim());
                cell.setLength(0);
            } else if (c == '\n') {
                row.add(cell.toString().trim());
                cell.setLength(0);
                if (!isEmptyRow(row)) {
                    rows.add(row);
                }
                row = new ArrayList<String>();
            } else if (c != '\r') {
                cell.append(c);
            }
        }
        if (cell.length() > 0 || !row.isEmpty()) {
            row.add(cell.toString().trim());
            if (!isEmptyRow(row)) {
                rows.add(row);
            }
        }
        return rows;
    }

    private static boolean isEmptyRow(List<String> row) {
        for (int i = 0; i < row.size(); i++) {
            if (row.get(i) != null && !row.get(i).trim().isEmpty()) {
                return false;
            }
        }
        return true;
    }

    // ==================== 表格行 → 题目 ====================

    private static final class Header {
        int stemCol = -1;
        int answerCol = -1;
        int typeCol = -1;
        int noteCol = -1;
        int sourceCol = -1;
        int optAnyCol = -1;
        int[] optCols = new int[]{-1, -1, -1, -1, -1, -1, -1, -1};
    }

    static List<BankQuestion> rowsToQuestions(List<List<String>> rows) {
        List<BankQuestion> out = new ArrayList<BankQuestion>();
        if (rows == null || rows.isEmpty()) {
            return out;
        }
        Header header = null;
        int headerRow = -1;
        int scan = Math.min(5, rows.size());
        for (int r = 0; r < scan; r++) {
            Header cand = detectHeader(rows.get(r));
            if (cand != null) {
                header = cand;
                headerRow = r;
                break;
            }
        }
        for (int r = headerRow + 1; r < rows.size(); r++) {
            List<String> row = rows.get(r);
            if (row == null || isEmptyRow(row)) {
                continue;
            }
            BankQuestion q;
            if (header != null) {
                q = fromMappedRow(row, header);
            } else {
                q = fromPositionalRow(row);
            }
            if (q != null && q.valid()) {
                out.add(q);
            }
        }
        return out;
    }

    private static Header detectHeader(List<String> row) {
        Header h = new Header();
        boolean any = false;
        for (int i = 0; i < row.size(); i++) {
            String raw = row.get(i) == null ? "" : row.get(i);
            String c = BankText.normalize(raw);
            if (c.isEmpty()) {
                continue;
            }
            if (c.contains("题干") || c.contains("题目") || c.contains("问题") || c.contains("试题")
                    || c.equals("stem") || c.equals("title") || c.equals("question")) {
                if (h.stemCol < 0) {
                    h.stemCol = i;
                }
                any = true;
                continue;
            }
            if (c.contains("答案") || c.contains("answer") || c.contains("correct")) {
                if (h.answerCol < 0) {
                    h.answerCol = i;
                }
                any = true;
                continue;
            }
            if (c.contains("题型") || c.contains("类型") || c.equals("type")) {
                if (h.typeCol < 0) {
                    h.typeCol = i;
                }
                any = true;
                continue;
            }
            if (c.contains("解析") || c.contains("备注") || c.contains("note") || c.contains("explain")
                    || c.contains("分析")) {
                if (h.noteCol < 0) {
                    h.noteCol = i;
                }
                any = true;
                continue;
            }
            if (c.contains("来源") || c.contains("出处") || c.contains("source")) {
                if (h.sourceCol < 0) {
                    h.sourceCol = i;
                }
                any = true;
                continue;
            }
            int letter = optionLetterOfHeader(c);
            if (letter >= 0) {
                if (h.optCols[letter] < 0) {
                    h.optCols[letter] = i;
                }
                any = true;
                continue;
            }
            if (c.contains("选项") || c.equals("option") || c.equals("options")) {
                if (h.optAnyCol < 0) {
                    h.optAnyCol = i;
                }
                any = true;
            }
        }
        return any ? h : null;
    }

    /** 表头里「选项A / A / 选项1」这类列的字母序号（0=A）；认不出返回 -1。 */
    private static int optionLetterOfHeader(String c) {
        String s = c.startsWith("选项") ? c.substring(2) : c;
        if (s.startsWith("option")) {
            s = s.substring(6);
        }
        s = s.replace("内容", "").replace("文本", "");
        if (s.length() == 1) {
            char ch = s.charAt(0);
            if (ch >= 'a' && ch <= 'h') {
                return ch - 'a';
            }
            if (ch >= '1' && ch <= '8') {
                return ch - '1';
            }
        }
        return -1;
    }

    private static BankQuestion fromMappedRow(List<String> row, Header h) {
        BankQuestion q = new BankQuestion();
        q.stem = cell(row, h.stemCol);
        q.answer = stripAnswerLabel(cell(row, h.answerCol));
        q.note = cell(row, h.noteCol);
        q.source = cell(row, h.sourceCol);
        for (int l = 0; l < h.optCols.length; l++) {
            String v = cell(row, h.optCols[l]);
            if (!v.isEmpty()) {
                q.options.add((char) ('A' + l) + ". " + v);
            }
        }
        String any = cell(row, h.optAnyCol);
        if (!any.isEmpty()) {
            q.options.addAll(splitOptions(any));
        }
        String rawType = cell(row, h.typeCol);
        q.type = BankText.inferType(rawType, q.options, q.answer);
        if (q.stem.isEmpty() && h.stemCol < 0) {
            // 没有题干列：退回位置推断
            return fromPositionalRow(row);
        }
        if (q.stem.isEmpty()) {
            return null;
        }
        return q;
    }

    private static BankQuestion fromPositionalRow(List<String> row) {
        List<String> cells = new ArrayList<String>();
        for (int i = 0; i < row.size(); i++) {
            String v = row.get(i) == null ? "" : row.get(i).trim();
            if (!v.isEmpty()) {
                cells.add(v);
            }
        }
        if (cells.size() < 2) {
            return null;
        }
        BankQuestion q = new BankQuestion();
        q.stem = cells.get(0);
        q.answer = stripAnswerLabel(cells.get(cells.size() - 1));
        if (cells.size() > 2) {
            List<String> mids = cells.subList(1, cells.size() - 1);
            if (looksLikeOptionCells(mids)) {
                for (int i = 0; i < mids.size(); i++) {
                    q.options.add(mids.get(i));
                }
            } else {
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < mids.size(); i++) {
                    if (i > 0) {
                        sb.append(' ');
                    }
                    sb.append(mids.get(i));
                }
                q.options.addAll(splitOptions(sb.toString()));
            }
        }
        q.type = BankText.inferType("", q.options, q.answer);
        return q;
    }

    private static boolean looksLikeOptionCells(List<String> mids) {
        if (mids.isEmpty()) {
            return false;
        }
        for (int i = 0; i < mids.size(); i++) {
            if (!P_OPT_LINE.matcher(mids.get(i)).matches()) {
                return false;
            }
        }
        return true;
    }

    private static String cell(List<String> row, int idx) {
        if (row == null || idx < 0 || idx >= row.size()) {
            return "";
        }
        String v = row.get(idx);
        return v == null ? "" : v.trim();
    }

    // ==================== xlsx ====================

    static List<BankQuestion> parseXlsx(byte[] data) throws Exception {
        Map<String, byte[]> zip = readZip(data);
        List<String> shared = new ArrayList<String>();
        byte[] ss = zip.get("xl/sharedstrings.xml");
        if (ss != null) {
            shared = parseSharedStrings(new String(ss, StandardCharsets.UTF_8));
        }
        byte[] sheet = zip.get("xl/worksheets/sheet1.xml");
        if (sheet == null) {
            for (Map.Entry<String, byte[]> e : zip.entrySet()) {
                String k = e.getKey();
                if (k.startsWith("xl/worksheets/sheet") && k.endsWith(".xml") && !k.contains("_rels")) {
                    sheet = e.getValue();
                    break;
                }
            }
        }
        if (sheet == null) {
            throw new IllegalArgumentException("xlsx 里没有找到工作表（xl/worksheets/sheet*.xml）");
        }
        List<List<String>> rows = parseSheetXml(new String(sheet, StandardCharsets.UTF_8), shared);
        if (rows.isEmpty()) {
            throw new IllegalArgumentException("xlsx 工作表是空的");
        }
        return rowsToQuestions(rows);
    }

    static List<String> parseSharedStrings(String xml) {
        List<String> out = new ArrayList<String>();
        Matcher m = P_SI.matcher(xml);
        while (m.find()) {
            out.add(collectText(m.group(1)));
        }
        return out;
    }

    /** 把一个片段里所有 &lt;t&gt; 的文本拼起来（富文本会被拆成多个 t）。 */
    static String collectText(String block) {
        StringBuilder sb = new StringBuilder();
        if (block == null) {
            return "";
        }
        Matcher m = P_T.matcher(block);
        while (m.find()) {
            sb.append(unescapeXml(m.group(1)));
        }
        return sb.toString();
    }

    static List<List<String>> parseSheetXml(String xml, List<String> shared) {
        List<List<String>> rows = new ArrayList<List<String>>();
        Matcher rm = P_ROW.matcher(xml);
        while (rm.find()) {
            String rowXml = rm.group(1);
            TreeMap<Integer, String> cells = new TreeMap<Integer, String>();
            int maxCol = 0;
            Matcher cm = P_CELL.matcher(rowXml);
            int next = 0;
            while (cm.find()) {
                String attrs = cm.group(1) == null ? "" : cm.group(1);
                String body = cm.group(2) == null ? "" : cm.group(2);
                int col = colIndex(attrs);
                if (col < 0) {
                    col = next;
                }
                next = col + 1;
                cells.put(Integer.valueOf(col), cellValue(attrs, body, shared));
                if (col + 1 > maxCol) {
                    maxCol = col + 1;
                }
            }
            List<String> row = new ArrayList<String>();
            for (int c = 0; c < maxCol; c++) {
                String v = cells.get(Integer.valueOf(c));
                row.add(v == null ? "" : v);
            }
            if (!isEmptyRow(row)) {
                rows.add(row);
            }
        }
        return rows;
    }

    private static String cellValue(String attrs, String body, List<String> shared) {
        String t = attr(attrs, "t");
        if ("s".equals(t)) {
            String v = tagText(body, "v");
            int idx = parseIntSafe(v, -1);
            if (idx >= 0 && shared != null && idx < shared.size()) {
                return shared.get(idx);
            }
            return "";
        }
        if ("inlineStr".equals(t)) {
            return collectText(body);
        }
        if ("b".equals(t)) {
            String v = tagText(body, "v");
            return ("1".equals(v) || "true".equalsIgnoreCase(v)) ? "TRUE" : "FALSE";
        }
        return unescapeXml(tagText(body, "v"));
    }

    private static String attr(String attrs, String name) {
        if (attrs == null || name == null) {
            return "";
        }
        Matcher m = Pattern.compile("(?:^|\\s)" + name + "\\s*=\\s*\"([^\"]*)\"").matcher(attrs);
        return m.find() ? m.group(1) : "";
    }

    private static String tagText(String body, String tag) {
        if (body == null || body.isEmpty()) {
            return "";
        }
        Matcher m = Pattern.compile("<" + tag + "(?:\\s[^>]*)?>(.*?)</" + tag + ">", Pattern.DOTALL)
                .matcher(body);
        return m.find() ? m.group(1) : "";
    }

    /** 单元格 r="C5" → 列序号 2；拿不到返回 -1。 */
    private static int colIndex(String attrs) {
        String ref = attr(attrs, "r");
        if (ref.isEmpty()) {
            return -1;
        }
        int p = 0;
        int col = 0;
        boolean any = false;
        while (p < ref.length()) {
            char c = Character.toUpperCase(ref.charAt(p));
            if (c >= 'A' && c <= 'Z') {
                col = col * 26 + (c - 'A' + 1);
                any = true;
                p++;
            } else {
                break;
            }
        }
        return any ? col - 1 : -1;
    }

    private static int parseIntSafe(String s, int fallback) {
        try {
            return Integer.parseInt(s == null ? "" : s.trim());
        } catch (Throwable t) {
            return fallback;
        }
    }

    // ==================== docx ====================

    static List<BankQuestion> parseDocx(byte[] data) throws Exception {
        Map<String, byte[]> zip = readZip(data);
        byte[] doc = zip.get("word/document.xml");
        if (doc == null) {
            throw new IllegalArgumentException("docx 里没有 word/document.xml");
        }
        List<String> paragraphs = parseDocxParagraphs(new String(doc, StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < paragraphs.size(); i++) {
            sb.append(paragraphs.get(i)).append('\n');
        }
        return parseLines(sb.toString());
    }

    static List<String> parseDocxParagraphs(String xml) {
        List<String> out = new ArrayList<String>();
        Matcher pm = P_PAR.matcher(xml);
        while (pm.find()) {
            String p = pm.group(1);
            StringBuilder sb = new StringBuilder();
            Matcher tm = P_WT.matcher(p);
            while (tm.find()) {
                sb.append(unescapeXml(tm.group(1)));
            }
            String line = sb.toString().trim();
            if (!line.isEmpty()) {
                out.add(line);
            }
        }
        return out;
    }

    // ==================== txt ====================

    /**
     * 逐行解析：
     *   一行里有 | 或 \t → 「题干|选项|答案」或「题干|答案」，直接成题；
     *   否则按多行块累积：非选项/非答案行 = 新题干，选项行 = 选项，「答案：x」= 答案。
     */
    static List<BankQuestion> parseLines(String text) {
        List<BankQuestion> out = new ArrayList<BankQuestion>();
        if (text == null) {
            return out;
        }
        String t = text;
        if (t.length() > 0 && t.charAt(0) == '\uFEFF') {
            t = t.substring(1);
        }
        String[] lines = t.split("\\r?\\n");
        BankQuestion cur = null;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].trim();
            if (line.isEmpty()) {
                continue;
            }
            String[] parts = splitRecord(line);
            if (parts != null) {
                BankQuestion q = fromRecord(parts);
                if (q != null) {
                    out.add(q);
                }
                cur = null;
                continue;
            }
            Matcher am = P_ANS_LINE.matcher(line);
            if (am.find()) {
                if (cur != null) {
                    cur.answer = stripAnswerLabel(am.group(2));
                    finish(cur, out);
                    cur = null;
                }
                continue;
            }
            Matcher om = P_OPT_LINE.matcher(line);
            if (om.matches() && cur != null && cur.stem.length() > 0) {
                cur.options.add(line);
                continue;
            }
            // 新的题干
            if (cur != null) {
                finish(cur, out);
            }
            cur = new BankQuestion();
            cur.stem = BankText.stripNumbering(line);
        }
        if (cur != null) {
            finish(cur, out);
        }
        return out;
    }

    private static void finish(BankQuestion q, List<BankQuestion> out) {
        if (q == null) {
            return;
        }
        if (q.stem != null && q.stem.length() > MAX_STEM_LEN) {
            return;
        }
        q.type = BankText.inferType("", q.options, q.answer);
        if (q.valid()) {
            out.add(q);
        }
    }

    /** 一行里按 | 或 \t 切成多段；不足 2 段（或含 | 但只有一段）返回 null。 */
    private static String[] splitRecord(String line) {
        String l = line.replace('｜', '|');
        int bar = l.indexOf('|');
        int tab = l.indexOf('\t');
        List<String> segs = new ArrayList<String>();
        if (bar > 0 && (tab < 0 || bar < tab)) {
            splitInto(l, '|', segs);
        } else if (tab > 0) {
            splitInto(l, '\t', segs);
        } else {
            return null;
        }
        if (segs.size() < 2) {
            return null;
        }
        return segs.toArray(new String[0]);
    }

    private static void splitInto(String l, char sep, List<String> segs) {
        int from = 0;
        for (int i = 0; i <= l.length(); i++) {
            if (i == l.length() || l.charAt(i) == sep) {
                segs.add(l.substring(from, i).trim());
                from = i + 1;
            }
        }
    }

    /** 「题干|选项|答案」→ BankQuestion；2 段是「题干|答案」。 */
    private static BankQuestion fromRecord(String[] parts) {
        if (parts == null || parts.length < 2) {
            return null;
        }
        String stem = BankText.stripNumbering(parts[0]);
        if (stem.isEmpty()) {
            return null;
        }
        BankQuestion q = new BankQuestion();
        q.stem = stem;
        q.answer = stripAnswerLabel(parts[parts.length - 1]);
        if (parts.length > 2) {
            StringBuilder opts = new StringBuilder();
            for (int i = 1; i < parts.length - 1; i++) {
                if (i > 1) {
                    opts.append(' ');
                }
                opts.append(parts[i]);
            }
            q.options.addAll(splitOptions(opts.toString()));
        }
        if (q.answer.isEmpty()) {
            return null;
        }
        q.type = BankText.inferType("", q.options, q.answer);
        return q;
    }

    /** 把「A.xx B.yy C.zz」切成 ["A.xx","B.yy","C.zz"]；没有字母标签时按 \t 或连续空格切。 */
    static List<String> splitOptions(String s) {
        List<String> out = new ArrayList<String>();
        if (s == null) {
            return out;
        }
        String t = BankText.toHalfWidth(s).trim();
        if (t.isEmpty()) {
            return out;
        }
        String[] parts = t.split("(?=(?<![A-Za-z0-9])[A-H][\\.、\\)）:：])");
        for (int i = 0; i < parts.length; i++) {
            String p = parts[i] == null ? "" : parts[i].trim();
            if (!p.isEmpty()) {
                out.add(p);
            }
        }
        if (out.size() <= 1) {
            out.clear();
            String[] byTab = t.split("[\t]+");
            if (byTab.length > 1) {
                for (int i = 0; i < byTab.length; i++) {
                    if (!byTab[i].trim().isEmpty()) {
                        out.add(byTab[i].trim());
                    }
                }
            }
        }
        return out;
    }

    private static String stripAnswerLabel(String s) {
        if (s == null) {
            return "";
        }
        String t = s.trim();
        String[] prefixes = {"正确答案是", "正确答案为", "正确答案", "答案是", "答案为", "答案", "answer",
                "答", "标准答案"};
        boolean changed = true;
        int guard = 0;
        while (changed && guard++ < 8) {
            changed = false;
            for (int i = 0; i < prefixes.length; i++) {
                if (t.toLowerCase(Locale.ROOT).startsWith(prefixes[i])) {
                    t = t.substring(prefixes[i].length()).trim();
                    changed = true;
                }
            }
            while (t.length() > 0 && "：:、.。【】[]（）()　 ".indexOf(t.charAt(0)) >= 0) {
                t = t.substring(1).trim();
                changed = true;
            }
        }
        return t;
    }

    // ==================== zip / xml 工具 ====================

    /** 只取出解析需要的条目（sharedStrings / worksheets / document.xml），其余跳过不占内存。 */
    static Map<String, byte[]> readZip(byte[] data) throws Exception {
        Map<String, byte[]> out = new LinkedHashMap<String, byte[]>();
        if (data == null || data.length == 0) {
            throw new IllegalArgumentException("zip 数据为空");
        }
        ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(data));
        long total = 0L;
        byte[] buf = new byte[16384];
        try {
            ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                String name = e.getName() == null ? "" : e.getName().toLowerCase(Locale.ROOT);
                if (name.startsWith("/")) {
                    name = name.substring(1);
                }
                boolean want = name.equals("xl/sharedstrings.xml")
                        || name.equals("word/document.xml")
                        || (name.startsWith("xl/worksheets/sheet") && name.endsWith(".xml"));
                if (!want) {
                    continue;
                }
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                int n;
                while ((n = zis.read(buf)) > 0) {
                    bos.write(buf, 0, n);
                    total += n;
                    if (total > MAX_FILE_BYTES) {
                        throw new IllegalArgumentException("压缩包解压后超过 32MB 上限");
                    }
                }
                out.put(name, bos.toByteArray());
            }
            if (out.isEmpty()) {
                throw new IllegalArgumentException("压缩包里没有可识别的表格 / 文档条目（不是 xlsx 或 docx？）");
            }
        } finally {
            try {
                zis.close();
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    static String unescapeXml(String s) {
        if (s == null) {
            return "";
        }
        if (s.indexOf('&') < 0) {
            return s;
        }
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != '&') {
                sb.append(c);
                continue;
            }
            int semi = s.indexOf(';', i);
            if (semi < 0 || semi - i > 10) {
                sb.append(c);
                continue;
            }
            String ent = s.substring(i + 1, semi);
            String rep = null;
            if ("amp".equals(ent)) {
                rep = "&";
            } else if ("lt".equals(ent)) {
                rep = "<";
            } else if ("gt".equals(ent)) {
                rep = ">";
            } else if ("quot".equals(ent)) {
                rep = "\"";
            } else if ("apos".equals(ent)) {
                rep = "'";
            } else if (ent.startsWith("#x") || ent.startsWith("#X")) {
                try {
                    rep = new String(Character.toChars(Integer.parseInt(ent.substring(2), 16)));
                } catch (Throwable ignored) {
                }
            } else if (ent.startsWith("#")) {
                try {
                    rep = new String(Character.toChars(Integer.parseInt(ent.substring(1))));
                } catch (Throwable ignored) {
                }
            }
            if (rep == null) {
                sb.append(c);
            } else {
                sb.append(rep);
                i = semi;
            }
        }
        return sb.toString();
    }

    // ==================== 去重 ====================

    /** 按题干归一化去重（保留先出现的那条）。 */
    static List<BankQuestion> dedup(List<BankQuestion> in) {
        List<BankQuestion> out = new ArrayList<BankQuestion>();
        if (in == null) {
            return out;
        }
        LinkedHashMap<String, BankQuestion> map = new LinkedHashMap<String, BankQuestion>();
        for (int i = 0; i < in.size(); i++) {
            BankQuestion q = in.get(i);
            if (q == null || !q.valid()) {
                continue;
            }
            String key = q.dedupKey();
            if (key.isEmpty()) {
                continue;
            }
            if (!map.containsKey(key)) {
                map.put(key, q);
            }
        }
        out.addAll(map.values());
        return out;
    }

    /** 只返回 incoming 里「existing 中还没有的」那些（合并导入用）。 */
    static List<BankQuestion> onlyNew(List<BankQuestion> existing, List<BankQuestion> incoming) {
        List<BankQuestion> out = new ArrayList<BankQuestion>();
        java.util.HashSet<String> seen = new java.util.HashSet<String>();
        if (existing != null) {
            for (int i = 0; i < existing.size(); i++) {
                BankQuestion q = existing.get(i);
                if (q != null) {
                    seen.add(q.dedupKey());
                }
            }
        }
        if (incoming == null) {
            return out;
        }
        for (int i = 0; i < incoming.size(); i++) {
            BankQuestion q = incoming.get(i);
            if (q == null || !q.valid()) {
                continue;
            }
            String key = q.dedupKey();
            if (key.isEmpty() || seen.contains(key)) {
                continue;
            }
            seen.add(key);
            out.add(q);
        }
        return out;
    }
}
