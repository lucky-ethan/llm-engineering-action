package local.assistant;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.ZoneId;

@SpringBootApplication
@EnableConfigurationProperties(TravelDesk.KnowledgeSettings.class)
public class TravelDesk {
    public static void main(String[] args) {
        SpringApplication.run(TravelDesk.class, args);
    }

    @ConfigurationProperties("assistant")
    record KnowledgeSettings(Path data, String backend, int mysqlPort, String mysqlPassword,
                             int redisPort, String redisPassword, double vectorMinScore,
                             String vectorBackend, int qdrantPort, String qdrantKey, Path rerankDir, boolean rerankEnabled) {
        // Avoid printing credentials if the bean is logged.
        @Override public String toString() { return "KnowledgeSettings[" + backend + ", " + vectorBackend + "]"; }
    }

    @Bean
    KnowledgeBase knowledgeBase(KnowledgeSettings config, EmbeddingModel embeddings, ObjectMapper json) throws IOException {
        String namespace = switch (config.backend) {
            case "local" -> "file:" + config.data.toAbsolutePath().normalize();
            case "mysql-redis" -> "mysql:127.0.0.1:" + config.mysqlPort + "/traveldesk";
            default -> throw new IllegalArgumentException("KNOWLEDGE_BACKEND 仅支持 local 或 mysql-redis");
        };
        VectorDatabase database = switch (config.vectorBackend) {
            case "local" -> null;
            case "qdrant" -> new QdrantIndex(json, config.qdrantPort, config.qdrantKey, namespace);
            default -> throw new IllegalArgumentException("VECTOR_BACKEND 仅支持 local 或 qdrant");
        };
        var reranker = new OnnxReranker(config.rerankDir, config.rerankEnabled);
        if ("mysql-redis".equals(config.backend)) {
            if (config.mysqlPassword.isBlank() || config.redisPassword.isBlank()) {
                throw new IllegalArgumentException("请设置 TRAVEL_MYSQL_PASSWORD 和 TRAVEL_REDIS_PASSWORD。");
            }
            String url = "jdbc:mysql://127.0.0.1:" + config.mysqlPort +
                    "/traveldesk?connectTimeout=2500&socketTimeout=5000&rewriteBatchedStatements=true";
            var db = new KnowledgeBase(new JdbcSegments(url, "traveldesk", config.mysqlPassword),
                    new ParentCache.Redis(config.redisPort, config.redisPassword),
                    embeddings, config.vectorMinScore, database, reranker);
            return db;
        }
        boolean firstRun = Files.notExists(config.data);
        KnowledgeBase kb = new KnowledgeBase(new FileSegments(config.data), new ParentCache.Local(),
                embeddings, config.vectorMinScore, database, reranker);
        if (firstRun) {
            kb.add("差旅管理办法（示例）.md", new ClassPathResource("static/example.md").getContentAsByteArray());
        }
        return kb;
    }

    @Bean
    EmbeddingModel embeddings(ObjectMapper json, TokenUsage usage, @Value("${assistant.port}") int port,
                              @Value("${assistant.embedding-model}") String model) {
        return new OllamaEmbeddings(json, port, model, usage);
    }

    @Bean
    PromptSizer promptSizer(@Value("${assistant.model}") String model,
                            @Value("${assistant.tokenizer}") Path tokenizer) {
        return new PromptSizer(model, tokenizer);
    }

    @Bean
    Assistant assistant(KnowledgeBase kb, Ollama model, ObjectMapper json, PromptSizer sizes,
                        @Value("${assistant.summary-threshold}") int threshold, DeskStore db) {
        var chat = new Assistant(kb, model, json, sizes, Clock.system(ZoneId.of("Asia/Shanghai")), threshold);
        chat.useSigningKey(db.meta("memo"));
        return chat;
    }

    @Bean
    Ollama ollama(ObjectMapper json, TokenUsage usage, @Value("${assistant.port}") int port,
                  @Value("${assistant.model}") String model,@Value("${assistant.helper-model:}") String helper) {
        return new Ollama(json, port, model, usage,helper);
    }
}
