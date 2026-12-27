package com.partserp;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;

@Component
class Store {
    final JdbcTemplate db;
    final ObjectMapper mapper;
    Store(JdbcTemplate db, ObjectMapper mapper) { this.db = db; this.mapper = mapper; }

    static Map<String,Object> map(Object... pairs) {
        var result = new LinkedHashMap<String,Object>();
        for (int i = 0; i < pairs.length; i += 2) result.put((String)pairs[i], pairs[i+1]);
        return result;
    }
    String json(Object data) {
        try { return mapper.writeValueAsString(data); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }
    Map<String,Object> parse(String json) {
        try { return mapper.readValue(json, new TypeReference<>() {}); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }
    static ResponseStatusException error(HttpStatus status, String message) {
        return new ResponseStatusException(status, message);
    }
    static void require(boolean test, String message) {
        if (!test) throw error(HttpStatus.UNPROCESSABLE_ENTITY, message);
    }
    static void conflict(boolean test, String message) {
        if (!test) throw error(HttpStatus.CONFLICT, message);
    }
    static String str(Map<String,Object> row, String key) {
        return Objects.toString(row.get(key), "").trim();
    }
    static String required(Map<String,Object> row, String key) {
        String value = str(row,key);
        require(!value.isBlank() && value.length() <= 500, "请填写 " + key);
        return value;
    }
    static long num(Map<String,Object> row, String key) {
        try { return new BigDecimal(required(row,key)).longValueExact(); }
        catch (ArithmeticException | NumberFormatException e) { throw error(HttpStatus.UNPROCESSABLE_ENTITY, key+" 必须为整数"); }
    }
    static BigDecimal money(Map<String,Object> row, String key) {
        try {
            var n = new BigDecimal(required(row,key)).setScale(2);
            require(n.signum() >= 0 && n.precision() <= 14, key+" 金额超出范围");
            return n;
        } catch (ArithmeticException | NumberFormatException e) { throw error(HttpStatus.UNPROCESSABLE_ENTITY,key+" 金额无效"); }
    }
    @SuppressWarnings("unchecked")
    static List<Map<String,Object>> lines(Map<String,Object> row) {
        if (!(row.get("lines") instanceof List<?> list) || list.isEmpty() || list.size()>100 ||
            list.stream().anyMatch(x -> !(x instanceof Map))) throw error(HttpStatus.UNPROCESSABLE_ENTITY,"明细必须为 1–100 行");
        return (List<Map<String,Object>>)list;
    }
    List<Map<String,Object>> list(String kind) {
        return db.query("SELECT id,body FROM business_document WHERE kind=? ORDER BY id DESC", (rs,i) -> {
            var b=parse(rs.getString(2)); b.put("id",rs.getLong(1)); return b;
        },kind);
    }
    Map<String,Object> get(String kind, long id) {
        return db.query("SELECT body FROM business_document WHERE kind=? AND id=?", (rs,i)->{
            var b=parse(rs.getString(1)); b.put("id",id); return b;
        },kind,id).stream().findFirst().orElseThrow(()->error(HttpStatus.NOT_FOUND,"单据或资料不存在"));
    }
    Map<String,Object> insert(String kind, Long origin, Map<String,Object> data) {
        data.put("version",1L);
        var key = new org.springframework.jdbc.support.GeneratedKeyHolder();
        db.update(connection -> {
            var stmt=connection.prepareStatement("INSERT INTO business_document(kind,origin,body) VALUES (?,?,?)", java.sql.Statement.RETURN_GENERATED_KEYS);
            stmt.setString(1,kind); stmt.setObject(2,origin); stmt.setString(3,json(data)); return stmt;
        },key);
        data.put("id", Objects.requireNonNull(key.getKey()).longValue());
        return data;
    }
    Map<String,Object> save(String kind, Map<String,Object> data) {
        data.put("version",num(data,"version")+1);
        db.update("UPDATE business_document SET body=? WHERE kind=? AND id=?",json(data),kind,num(data,"id"));
        return data;
    }
    void audit(String kind, String action, Map<String,Object> data, String actor, String source) {
        db.update("INSERT INTO business_event(kind,document_id,action,actor,source,snapshot) VALUES (?,?,?,?,?,?)",
            kind,num(data,"id"),action,actor,source,json(data));
    }
    long stock(long id) {
        return Optional.ofNullable(db.queryForObject("SELECT quantity FROM stock WHERE part_id=?",Long.class,id)).orElseThrow();
    }
    void move(long part, long delta, String kind, long source, String actor) {
        long before=stock(part), after=Math.addExact(before,delta);
        require(after>=0, "库存不足，单据已回滚");
        db.update("UPDATE stock SET quantity=? WHERE part_id=?",after,part);
        db.update("INSERT INTO stock_ledger(part_id,delta,before_qty,after_qty,source,source_id,actor) VALUES (?,?,?,?,?,?,?)",
            part,delta,before,after,kind,source,actor);
    }
}
