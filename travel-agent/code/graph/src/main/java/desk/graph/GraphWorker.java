package desk.graph;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.dbms.api.DatabaseManagementServiceBuilder;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** A private, local Neo4j process. No listening port; only the parent JVM supplies query templates. */
public final class GraphWorker {
    public static void main(String[] args) throws Exception {
        var output=System.out;
        System.setOut(System.err);
        var mapper=new ObjectMapper();
        var storage=new DatabaseManagementServiceBuilder(Path.of(args[0]))
                .setConfig(GraphDatabaseSettings.pagecache_memory,64L*1024*1024).build();
        try (var input=new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
            var db=storage.database(GraphDatabaseSettings.DEFAULT_DATABASE_NAME);
            String line;
            while ((line=input.readLine())!=null) {
                try {
                    var req=mapper.readTree(line);
                    @SuppressWarnings("unchecked")
                    Map<String,Object> parameters=mapper.convertValue(req.get("params"),Map.class);
                    var data=new ArrayList<Map<String,Object>>();
                    try (var tx=db.beginTx(8,TimeUnit.SECONDS)) {
                        try (var result=tx.execute(req.path("query").asText(),parameters)) {
                            while (result.hasNext() && data.size()<100) data.add(result.next());
                        }
                        tx.commit();
                    }
                    output.println(mapper.writeValueAsString(Map.of("rows",data)));
                } catch (Exception ex) {
                    System.err.println("Graph operation failed: "+ex.getClass().getSimpleName());
                    output.println("{\"error\":\"graph operation failed\"}");
                }
            }
        } finally { storage.shutdown(); }
    }
}
