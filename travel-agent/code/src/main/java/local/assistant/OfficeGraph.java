package local.assistant;

import com.fasterxml.jackson.databind.*;
import org.neo4j.driver.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Text2Cypher compiler for the local offices / hotels / station schema. No raw query from a request. */
@Component
final class OfficeGraph implements AutoCloseable {
    private static final String SEED="""
            UNWIND $rows AS r
            MERGE (c:DeskCity {code:r.city, source:'travel-demo-v1'})
            MERGE (o:DeskOffice {label:r.office, source:'travel-demo-v1'})
            MERGE (h:DeskHotel {label:r.hotel, source:'travel-demo-v1'})
            MERGE (s:DeskStation {label:r.station, source:'travel-demo-v1'})
            MERGE (c)-[:HAS_OFFICE]->(o)
            MERGE (o)-[a:PARTNER]->(h) SET a.minutes=r.walk
            MERGE (o)-[b:CONNECTED]->(s) SET b.minutes=r.ride
            """;
    private static List<Map<String,Object>> catalog() {
        return List.of(route("杭州","钱江办公点","湖畔商务酒店","杭州东站",8,21),
                route("杭州","钱江办公点","云杉酒店","杭州东站",13,21),
                route("上海","浦东办公点","滨江酒店","上海虹桥站",7,48),
                route("上海","浦东办公点","梧桐酒店","上海虹桥站",12,48),
                route("北京","海淀办公点","松庭宾馆","北京南站",9,42),
                route("深圳","南山办公点","海风酒店","深圳北站",10,30),
                route("成都","高新办公点","银杏酒店","成都东站",6,32),
                route("南京","河西办公点","石城酒店","南京南站",11,25));
    }

    private static Map<String,Object> route(String city,String office,String hotel,String station,int walk,int ride) {
        return Map.of("city",city,"office",office,"hotel",hotel,"station",station,"walk",walk,"ride",ride);
    }

    private final String backend;
    private final Path home, data;
    private final ObjectMapper json;
    private Driver driver;
    private LineProcess worker;
    private volatile boolean seeded;

    OfficeGraph(TravelDesk.KnowledgeSettings config,ObjectMapper json,@Value("${assistant.graph}") String backend,
                @Value("${assistant.graph-dir}") Path home,@Value("${assistant.neo4j-port}") int port,
                @Value("${assistant.neo4j-user}") String user,@Value("${assistant.neo4j-password}") String password) {
        this.backend=backend;
        this.json=json;
        this.home=home.toAbsolutePath();
        data=config.data().toAbsolutePath().resolve(".neo4j");
        if (backend.equals("bolt")) {
            if (password.isBlank() || port<1 || port>65535) throw new IllegalArgumentException("请配置本机 Neo4j 端口和密码。");
            var options=Config.builder().withoutEncryption().withMaxConnectionPoolSize(4)
                    .withConnectionTimeout(3,TimeUnit.SECONDS).withConnectionAcquisitionTimeout(5,TimeUnit.SECONDS)
                    .withMaxTransactionRetryTime(2,TimeUnit.SECONDS).build();
            driver=GraphDatabase.driver("bolt://127.0.0.1:"+port,AuthTokens.basic(user,password),options);
        } else if (!Set.of("local","off").contains(backend)) throw new IllegalArgumentException("GRAPH_BACKEND 支持 local、bolt 和 off。");
    }

    String status() {
        if (backend.equals("off")) return "未启用";
        if (backend.equals("local") && !installed()) return "尚未安装 Neo4j 本地引擎";
        return "Neo4j · "+(backend.equals("bolt")?"Bolt":"本地引擎")+(seeded?" · 已连接":" · 按需启动");
    }
    private boolean installed() {
        return Files.isRegularFile(home.resolve("target/classes/desk/graph/GraphWorker.class"))
                && Files.isDirectory(home.resolve("target/dependency"));
    }

    private JsonNode execute(String cypher,Map<String,Object> bindings) throws IOException {
        if (driver!=null) {
            try (var session=driver.session()) {
                var result=session.run(cypher,bindings,TransactionConfig.builder().withTimeout(java.time.Duration.ofSeconds(8)).build());
                return json.valueToTree(result.list(record->record.asMap()));
            } catch (RuntimeException ex) { throw new IOException("Neo4j connection failed",ex); }
        }
        if (worker==null || !worker.alive()) throw new IOException("Neo4j process unavailable");
        var answer=worker.exchange(Map.of("query",cypher,"params",bindings),null,seeded?12:40);
        if (!answer.path("rows").isArray()) throw new IOException("Invalid graph response");
        return answer.get("rows");
    }

    static boolean hasScope(String text) {
        if (!Trips.city(text).isBlank() || text.matches("(?s).*(全部|所有|全公司|各城市|各地).*")) return true;
        return catalog().stream().anyMatch(row->List.of("office","station","hotel").stream()
                .anyMatch(k->text.contains((String)row.get(k))));
    }
    record Lookup(String statement,Map<String,Object> params,boolean transport) {}
    static Lookup compile(String text) {
        boolean transport=text.matches("(?s).*(车站|高铁站|火车站|交通|通勤|怎么去|站点|地铁|东站|南站|虹桥站|北站).*");
        return compile(text,transport);
    }
    private static Lookup compile(String text,boolean transport) {
        String relation=transport?"CONNECTED":"PARTNER";
        String label=transport?"DeskStation":"DeskHotel";
        String city=Trips.city(text);
        String office="",destination="";
        for (var row:catalog()) {
            if (text.contains((String)row.get("office"))) office=(String)row.get("office");
            String selected=(String)row.get(transport?"station":"hotel");
            if (text.contains(selected)) destination=selected;
        }
        String statement="MATCH (c:DeskCity {source:'travel-demo-v1'})-[:HAS_OFFICE]->(o:DeskOffice)-[r:"
                +relation+"]->(p:"+label+")\n"
                + "WHERE o.source='travel-demo-v1' AND p.source='travel-demo-v1' AND ($city='' OR c.code=$city) "
                + "AND ($office='' OR o.label=$office) AND ($destination='' OR p.label=$destination)\n"
                +"RETURN DISTINCT c.code AS city,o.label AS office,p.label AS destination,r.minutes AS minutes "
                +"ORDER BY minutes,city LIMIT "+(text.contains("最近的") || text.contains("最快")?"1":"20");
        return new Lookup(statement,Map.of("city",city,"office",office,"destination",destination),transport);
    }

    synchronized Evidence query(String text) throws IOException {
        if (backend.equals("off")) throw new IOException("Graph disabled");
        if (backend.equals("local") && (worker==null || !worker.alive())) {
            if (worker!=null) worker.close();
            if (!installed()) throw new IOException("Graph unavailable");
            seeded=false;
            if (Files.isSymbolicLink(data)) throw new IOException("Unsafe Neo4j directory");
            String cp=home.resolve("target/classes")+File.pathSeparator+home.resolve("target/dependency/*");
            worker=new LineProcess(json,List.of(Path.of(System.getProperty("java.home"),"bin","java").toString(),"-Xms80m","-Xmx480m",
                    "-Dfile.encoding=UTF-8","-cp",cp,"desk.graph.GraphWorker",data.toString()));
        }
        if (!seeded) {
            execute(SEED,Map.of("rows",catalog()));
            seeded=true;
        }
        var lookup=compile(text);
        boolean combined=lookup.transport && text.matches("(?s).*(酒店|宾馆|住宿).*");
        var lookups=combined?List.of(compile(text,false),lookup):List.of(lookup);
        var rows=new ArrayList<List<String>>();
        var statements=new StringJoiner("\n\n");
        for (var link:lookups) {
            statements.add(link.statement);
            for (var item:execute(link.statement,link.params)) {
                rows.add(List.of(item.get("city").asText(),item.get("office").asText(),
                        item.get("destination").asText(),(combined?(link.transport?"车程 ":"步行 "):"")+item.get("minutes").asText()+" 分钟"));
            }
        }
        String what=combined?"酒店及车站":lookup.transport?"交通枢纽":"协议酒店";
        return new Evidence("graph","办公点与"+what+" · 示例图谱",
                rows.isEmpty()?"图谱里没有匹配的关系。":"找到 "+rows.size()+" 条关系。距离与时间为演示数据。",
                List.of("城市","办公点",what,combined?"所需时间":lookup.transport?"车程":"步行"),rows,statements.toString(),false);
    }

    @Override public synchronized void close() {
        if (worker!=null) worker.close();
        if (driver!=null) driver.close();
    }
}
