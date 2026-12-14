package local.assistant;

import java.text.Normalizer;
import java.util.*;
import java.util.regex.Pattern;

/** Route explicit estimates before generation. Only labeled amounts from the question are eligible. */
final class BudgetRequest {
    private static final Pattern TRAVEL = Pattern.compile("差旅|出差|往返|来回|房费|住宿|酒店|[天日].{0,4}[晚夜]");
    private static final Pattern INTENT = Pattern.compile(
            "(?:算|估).{0,16}(?:预算|差旅费|费用|总额|花费|开销|多少钱)"
            + "|(?:预算|差旅费|总费用|总花费|一共|合计|总共)(?:是|为|大概|需要|要花|花)?多少"
            + "|(?:总预算|差旅预算|出差预算|算预算)[。?!]?$");
    private static final String COUNT = "(?<![\\d.负零一二三四五六七八九十百两-])(\\d+|[零一二三四五六七八九十两])";
    private static final String PRICE = "(?:为|是|共|共计|总额|合计|:)?(?:人民币|¥)?(-?\\d+(?:\\.\\d+)?)"
            + "(?=元|块|人民币|[,。、;?!]|每|住宿|酒店|往返|补贴|$)";
    private static final String HOTEL = "(?:房费|住宿费?|酒店费?)";
    private static final String SUBSIDY = "(?:餐饮补贴|餐补|补贴|津贴)";

    private record Field(String key, String label, Pattern pattern) {}
    private static final List<Field> FIELDS = List.of(
            new Field("days", "出差天数", Pattern.compile(COUNT + "天")),
            new Field("nights", "住宿晚数", Pattern.compile(COUNT + "[晚夜]")),
            new Field("transport", "往返交通总额", Pattern.compile(
                    "(?:往返|来回)(?:高铁|机票|动车|交通|车票|火车票|飞机)?(?:票|费|费用|票价)?" + PRICE)),
            new Field("hotelPerNight", "每晚房费", Pattern.compile("每晚" + HOTEL + "?" + PRICE)),
            new Field("allowancePerDay", "每日补贴", Pattern.compile(
                    "(?:每[日天]" + SUBSIDY + "|" + SUBSIDY + "每[日天])" + PRICE)));

    static String normalize(String text) {
        return Normalizer.normalize(text, Normalizer.Form.NFKC).replaceAll("\\s+", "")
                .replaceAll("(?<=\\d),(?=\\d{3}(?:\\D|$))", "")
                .replaceAll("(" + HOTEL + ")(\\d+(?:\\.\\d+)?)元?/晚", "每晚$1$2元")
                .replaceAll("(" + SUBSIDY + ")(\\d+(?:\\.\\d+)?)元?/[日天]", "每日$1$2元");
    }

    static boolean matches(String text) {
        return (TRAVEL.matcher(text).find() || text.contains("算预算")) && INTENT.matcher(text).find();
    }

    static Map<String, String> extract(String text) {
        Map<String, String> values = new HashMap<>();
        List<String> missing = new ArrayList<>();
        for (var field : FIELDS) {
            var match = field.pattern.matcher(text);
            if (!match.find()) {
                missing.add(field.label);
                continue;
            }
            String raw = match.group(1).replace('两', '二');
            int digit = "零一二三四五六七八九十".indexOf(raw);
            values.put(field.key, digit < 0 ? raw : String.valueOf(digit));
            if (match.find()) missing.add(field.label);
        }
        if (!missing.isEmpty()) {
            throw new IllegalArgumentException("请明确" + String.join("、", missing) + "，费用按人民币元填写，无费用请填 0");
        }
        return values;
    }
}
