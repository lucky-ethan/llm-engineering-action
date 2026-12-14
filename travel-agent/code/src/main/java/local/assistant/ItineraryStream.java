package local.assistant;

import java.io.IOException;
import java.util.*;
import java.util.regex.Pattern;

/** Buffer one planning sentence so an invented transit duration or service number is not streamed or saved. */
final class ItineraryStream implements Ollama.Tokens {
    private static final Pattern TRANSIT=Pattern.compile("高铁|动车|火车|飞机|航班|飞行|直达|车程|路程|交通|乘坐|车次|地铁|打车|通勤|行驶|耗时|用时");
    private static final Pattern CLAIM=Pattern.compile("(?<![\\d.])(?:\\d+(?:\\.\\d+)?|[零一二三四五六七八九十两半]+)"
            +"(?:[至到~～—-]\\d+(?:\\.\\d+)?)?(?:个?小时|分钟)|(?<![A-Za-z0-9])(?:[GDCZTK]|[A-Z]{2})\\d{2,5}(?!\\d)");
    private static final Pattern SUGGESTED=Pattern.compile("^(?:建议|推荐|首选|优先)(?:乘坐|搭乘|考虑|选择|乘|坐)?(高铁|动车|火车|地铁)");
    private static final Pattern BUFFER=Pattern.compile("预留|留足|提前|至少留|缓冲|余量|安检时间");
    private final Set<String> support=new HashSet<>();
    private final Ollama.Tokens output;
    private final StringBuilder sentence=new StringBuilder();
    private final StringBuilder delivered=new StringBuilder();
    private boolean warned;

    ItineraryStream(String question, List<String> references, Ollama.Tokens output) {
        this.output=output;
        collect(question);
        for(String fact:references) collect(fact);
    }
    private void collect(String text) {
        CLAIM.matcher(text.replaceAll("\\s+","")).results().forEach(match->support.add(match.group()));
    }
    @Override public void accept(String piece) throws IOException {
        for (int i=0;i<piece.length();i++) {
            char c=piece.charAt(i);
            sentence.append(c);
            if ("。！？；;!?\n".indexOf(c)>=0) flush();
        }
    }
    private void flush() throws IOException {
        if (sentence.isEmpty()) return;
        String value=sentence.toString();
        sentence.setLength(0);
        String clean=value.replaceAll("\\s+","");
        var claims=CLAIM.matcher(clean);
        while (claims.find()) {
            if (support.contains(claims.group())) continue;
            if (Character.isUpperCase(claims.group().charAt(0)) || TRANSIT.matcher(clean).find()
                    && !BUFFER.matcher(clean.substring(Math.max(0,claims.start()-9),claims.start())).find()) {
                var suggested=SUGGESTED.matcher(clean);
                String mode=suggested.find()?"建议优先考虑"+suggested.group(1)+"。":"";
                value=mode+(warned?"":"具体班次和路程时长请以实际查询为准。");
                warned=true;
                break;
            }
        }
        if (!value.isEmpty()) {
            output.accept(value);
            delivered.append(value);
        }
    }
    String finish() throws IOException { flush();return delivered.toString(); }
}
