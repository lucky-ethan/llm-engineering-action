package local.assistant;

import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import java.util.regex.Pattern;

import static local.assistant.DeskStore.*;

/** Natural language -> typed predicates -> one of a few read-only, parameterized SQL shapes. */
@RestController
@RequestMapping("/api/trips")
final class Trips {
    static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    static final List<String> CITIES = List.of("上海","杭州","深圳","北京","南京","成都","广州","武汉","西安","重庆","厦门","苏州","青岛","天津","长沙","宁波");
    static final List<String> TYPES = List.of("酒店","高铁","机票","用车","出差");
    static final List<String> PHASES = List.of("待审批","已批准","已预订","报销中","已报销","已取消","已驳回");
    private static final Pattern ORDER = Pattern.compile("(?i)TD-[0-9a-f]{10}");
    private final DeskStore db;
    Trips(DeskStore db) { this.db = db; }

    record Order(String id, String city, String kind, BigDecimal amount, LocalDate date, String status, String note, String requester) {}
    record Draft(String city, String kind, BigDecimal amount, LocalDate date, String note) {}
    record Action(String action) {}

    private static String orderId() { return "TD-" + id().substring(0,10).toUpperCase(Locale.ROOT); }
    static void seed(DeskStore db, String uid) {
        LocalDate today = LocalDate.now(ZONE);
        insert(db, uid, new Draft("上海","酒店",new BigDecimal("460.00"), today.withDayOfMonth(1),"示例 · 每晚房费"),"已报销");
        insert(db, uid, new Draft("杭州","高铁",new BigDecimal("235.00"), today,"示例 · 二等座"),"已预订");
        insert(db, uid, new Draft("北京","机票",new BigDecimal("980.00"),today.minusMonths(1),"示例 · 经济舱"),"已报销");
    }

    private static Order insert(DeskStore db, String uid, Draft d, String status) {
        if (d.city == null || !d.city.matches("[\\p{IsHan}a-zA-Z -]{1,24}") || d.city.isBlank() ||
                !TYPES.contains(Objects.toString(d.kind,"")) || d.amount == null || d.amount.scale() > 2 ||
                d.amount.signum() < 0 || d.amount.compareTo(BigDecimal.valueOf(1000000)) > 0 ||
                d.date == null || d.date.getYear() < 2000 || d.date.getYear() > 2199 || d.note != null && d.note.length() > 240) {
            throw new IllegalArgumentException("请提供目的地、类型、日期和 0～100 万元的金额，金额最多两位小数。");
        }
        String name=db.one("SELECT login FROM desk_users WHERE id=?",r->r.getString(1),uid);
        var order = new Order(orderId(),d.city.strip(),d.kind,d.amount,d.date,status,Objects.toString(d.note,"").strip(),name);
        db.execute("INSERT INTO desk_orders(id,uid,city,kind,amount,phase,trip_day,note,updated) VALUES(?,?,?,?,?,?,?,?,?)",
                order.id,uid,order.city,order.kind,order.amount,order.status,java.sql.Date.valueOf(order.date),order.note,now());
        return order;
    }

    @PostMapping Order create(@RequestAttribute("account") Account actor, @RequestBody Draft draft) {
        return insert(db, actor.id(), draft, "待审批");
    }

    private static Order map(java.sql.ResultSet r) throws java.sql.SQLException {
        return new Order(r.getString(1),r.getString(2),r.getString(3),r.getBigDecimal(4),
                r.getDate(5).toLocalDate(), r.getString(6), r.getString(7),r.getString(8));
    }
    private static final String FIELDS = "id,city,kind,amount,trip_day,phase,note,"+
            "(SELECT login FROM desk_users u WHERE u.id=desk_orders.uid) AS requester";

    @GetMapping List<Order> list(@RequestAttribute("account") Account actor,
                                @RequestParam(defaultValue="false") boolean review) {
        if (review) {
            actor.requireAdmin();
            return db.rows("SELECT " + FIELDS + " FROM desk_orders WHERE phase IN ('待审批','报销中') ORDER BY updated DESC LIMIT 100", Trips::map);
        }
        return db.rows("SELECT " + FIELDS + " FROM desk_orders WHERE uid=? ORDER BY updated DESC,id LIMIT 100", Trips::map, actor.id());
    }

    @PostMapping("/{orderId}/actions")
    Order action(@RequestAttribute("account") Account actor, @PathVariable String orderId, @RequestBody Action body) {
        return db.atomic(() -> {
            String op = Objects.toString(body.action,"");
            boolean review = Set.of("approve","reject","settle").contains(op);
            if (review) actor.requireAdmin();
            String scope = review ? "id=?" : "id=? AND uid=?";
            Object[] args = review ? new Object[]{orderId} : new Object[]{orderId,actor.id()};
            Order item = db.one("SELECT " + FIELDS + " FROM desk_orders WHERE " + scope + " FOR UPDATE",Trips::map,args);
            if (item == null) throw AccessFault.missing();
            String phase = switch (item.status + "/" + op) {
                case "待审批/approve" -> "已批准";
                case "待审批/reject" -> "已驳回";
                case "已批准/book" -> "已预订";
                case "已预订/reimburse" -> "报销中";
                case "报销中/settle" -> "已报销";
                case "待审批/cancel", "已批准/cancel", "已预订/cancel" -> "已取消";
                default -> throw new AccessFault(409,"该记录已变更或不允许此操作。");
            };
            db.execute("UPDATE desk_orders SET phase=?,updated=? WHERE id=? AND phase=?",phase,now(),item.id,item.status);
            return db.one("SELECT " + FIELDS + " FROM desk_orders WHERE id=?",Trips::map,item.id);
        });
    }

    static String city(String q) {
        return CITIES.stream().filter(q::contains).max(Comparator.comparingInt(q::lastIndexOf)).orElse("");
    }

    Evidence query(Account actor, String text) {
        String q = text.replace("动车","高铁").replace("住宿","酒店").replace("航班","机票");
        List<Object> args = new ArrayList<>();
        args.add(actor.id());
        var where = new StringBuilder(" FROM desk_orders WHERE uid=?");
        var id = ORDER.matcher(q);
        if (id.find()) {
            where.append(" AND id=?");
            args.add(id.group().toUpperCase(Locale.ROOT));
        }
        var cities = db.rows("SELECT DISTINCT city FROM desk_orders WHERE uid=?", r -> r.getString(1),actor.id());
        cities.addAll(CITIES);
        var hits = cities.stream().filter(q::contains).distinct().limit(12).toList();
        if (!hits.isEmpty()) {
            where.append(" AND city IN (").append(String.join(",", Collections.nCopies(hits.size(), "?"))).append(")");
            args.addAll(hits);
        }
        TYPES.stream().limit(4).filter(q::contains).findFirst().ifPresent(t -> { where.append(" AND kind=?"); args.add(t); });
        PHASES.stream().filter(q::contains).findFirst().ifPresent(t -> { where.append(" AND phase=?"); args.add(t); });
        LocalDate today = LocalDate.now(ZONE);
        if (q.matches(".*(上个月|上月|本月|这个月|当月|今年|去年|今天|上周|本周).*")) {
            LocalDate from = today.withDayOfMonth(1);
            LocalDate to;
            if (q.contains("今天")) { from=today; to=today.plusDays(1); }
            else if (q.contains("本周") || q.contains("上周")) {
                from = today.with(DayOfWeek.MONDAY).minusWeeks(q.contains("上周") ? 1 : 0);
                to = from.plusWeeks(1);
            } else if (q.contains("年")) {
                from = today.withDayOfYear(1).minusYears(q.contains("去年") ? 1 : 0);
                to = from.plusYears(1);
            } else {
                if (q.contains("上月") || q.contains("上个月")) from=from.minusMonths(1);
                to=from.plusMonths(1);
            }
            where.append(" AND trip_day>=? AND trip_day<?");
            args.add(java.sql.Date.valueOf(from));
            args.add(java.sql.Date.valueOf(to));
        }
        String totals = "SELECT COUNT(*),COALESCE(SUM(amount),0)" + where;
        record Totals(int count, BigDecimal amount) {}
        var count = db.one(totals,rs -> new Totals(rs.getInt(1),rs.getBigDecimal(2)), args.toArray());
        String order = q.matches(".*(最高|最贵|最大).*") ? "amount DESC" : "trip_day DESC";
        String sql = "SELECT " + FIELDS + where + " ORDER BY " + order + ",id LIMIT 12";
        var rows = db.rows(sql, Trips::map, args.toArray()).stream().map(o -> List.of(
                o.id, o.city, o.kind, o.amount.toPlainString(), o.status, o.date.toString())).toList();
        String summary = count.count() == 0 ? "没有符合条件的示例订单。" :
                "共 " + count.count + " 笔，订单金额合计 " + count.amount.setScale(2).toPlainString() + " 元。" +
                        (count.count > 12 ? "展示前 12 笔。" : "");
        return new Evidence("sql","我的差旅订单 · 本地演示",summary,
                List.of("订单编号","城市","类型","金额（元）","状态","出行日期"),rows,totals + "\n" + sql,false);
    }
}
