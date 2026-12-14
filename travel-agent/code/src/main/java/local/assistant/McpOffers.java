package local.assistant;

import com.fasterxml.jackson.databind.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.*;
import java.nio.file.*;
import java.util.*;

/** An operator-configured local MCP server. The model cannot choose executables, arguments or tool names. */
@Component
final class McpOffers implements AutoCloseable {
    record Result(Evidence card,String view) {}
    private final ObjectMapper json;
    private final String server;
    private final ToolResults cleaner;
    private LineProcess process;
    private int nextId;
    private static final String VERSION="2025-06-18";
    private static final String TOOL="travel_offers";

    McpOffers(ObjectMapper json,@Value("${assistant.mcp}") String server) {
        this.json=json;
        this.server=server;
        cleaner=new ToolResults(json);
    }
    boolean configured() { return !"off".equals(server) && Files.isRegularFile(Path.of(server)); }
    synchronized String status() {
        if (!configured()) return "未启用";
        return process!=null && process.alive() ? "已连接 · travel_offers" : "按需启动 · travel_offers";
    }
    private JsonNode rpc(String method,Map<String,Object> params) throws IOException {
        int id=++nextId;
        var reply=process.exchange(Map.of("jsonrpc","2.0","method",method,"id",id,"params",params),id,8);
        if (!reply.has("result")) throw new IOException("MCP result absent");
        return reply.get("result");
    }
    private void initialize() throws IOException {
        if (process!=null && process.alive()) return;
        close();
        if (!configured()) throw new IOException("MCP unavailable");
        var path=Path.of(server).toAbsolutePath();
        process=new LineProcess(json,List.of("python3","-I","-u",path.toString()));
        var hello=rpc("initialize",Map.of("protocolVersion",VERSION, "capabilities",Map.of(),
                "clientInfo",Map.of("name","travel-desk","version","1.0")));
        if (!VERSION.equals(hello.path("protocolVersion").asText()) || !hello.path("capabilities").has("tools"))
            throw new IOException("Incompatible MCP server");
        process.exchange(Map.of("jsonrpc","2.0","method","notifications/initialized"),-1,3);
        Map<String,Object> params=Map.of();
        for (int page=0;page<8;page++) {
            var list=rpc("tools/list",params);
            for (var tool:list.path("tools")) if (TOOL.equals(tool.path("name").asText())
                    && "object".equals(tool.at("/inputSchema/type").asText())) return;
            String cursor=list.path("nextCursor").asText("");
            if (cursor.isBlank()) break;
            params=Map.of("cursor",cursor);
        }
        throw new IOException("Offer tool missing");
    }

    synchronized Result compare(String query,ContextPlan plan) throws IOException {
        String city=Trips.city(query);
        if (city.isEmpty()) throw new IllegalArgumentException("请补充比价目的地，例如“杭州”。");
        boolean hotel=query.matches("(?s).*(酒店|住宿|宾馆).*");
        boolean transport=query.matches("(?s).*(交通|机票|火车|高铁|航班|动车|车票|查票).*");
        String category=hotel==transport?"全部":hotel?"酒店":"交通";
        try {
            initialize();
            var response=rpc("tools/call",Map.of("name",TOOL,"arguments",Map.of("city",city,"category",category)));
            if (response.path("isError").asBoolean()) throw new IOException("MCP tool failed");
            JsonNode body=response.get("structuredContent");
            if (body==null && response.at("/content/0/text").isTextual()) body=json.readTree(response.at("/content/0/text").textValue());
            if (body==null || !body.path("offers").isArray() || body.path("offers").size()>30 ||
                    !city.equals(body.path("city").asText())) throw new IOException("Invalid offer data");
            var rows=new ArrayList<List<String>>();
            for (var item:body.path("offers")) {
                if (!item.path("available").isBoolean() || !item.path("price").isNumber() ||
                        !item.path("product").isTextual() || item.path("product").asText().length()>90)
                    throw new IOException("Invalid offer");
                rows.add(List.of(item.path("product").asText(),item.get("price").asText()+item.path("unit").asText("元"),
                        item.get("available").booleanValue()?"可选":"暂无",item.hasNonNull("change")?item.get("change").asText()+" 元":"未提供"));
            }
            String raw=json.writeValueAsString(response);
            boolean disable=Boolean.FALSE.equals(plan.options.compactTools());
            String view=disable?raw:json.writeValueAsString(cleaner.compact(response));
            int size=plan.sizes.count(raw);
            int after=plan.sizes.count(view);
            if (after>=size) {view=raw;after=size;}
            plan.toolSize(disable?"disabled":size==after?"unchanged":"compacted",size,after);
            String hint=rows.isEmpty()?"该城市暂时没有示例报价。":"共 "+rows.size()+" 项。模拟单价仅供演示，不代表实时可售情况。";
            return new Result(new Evidence("mcp",city+" · "+category+"比价",hint,List.of("产品","示例价","状态","改签费"),rows,
                    "MCP stdio · tools/call · travel_offers",false),view);
        } catch (IOException | RuntimeException e) {
            close();
            throw new IOException("MCP 不可用",e);
        }
    }
    @Override public synchronized void close() {
        if (process!=null) { process.close(); process=null; }
    }
}
