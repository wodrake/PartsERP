package com.partserp;

import static com.partserp.Store.*;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;
import java.util.function.Supplier;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class Business {
    record User(String id, String role, List<String> permissions) {
        void need(String permission) {
            if(!permissions.contains(permission)) throw error(HttpStatus.FORBIDDEN,"当前岗位未获此业务权限");
        }
        void allows(String... roles) {
            if (!List.of(roles).contains(role)) throw error(HttpStatus.FORBIDDEN,"当前岗位无权操作");
        }
        boolean prices() { return permissions.contains("quotes"); }
    }
    final Store s;
    Business(Store store) { s=store; }

    @Transactional
    public Map<String,Object> write(User user, String action, String key, Map<String,Object> body,
                                    Supplier<Map<String,Object>> command) {
        require(key!=null && key.matches("[A-Za-z0-9._:-]{8,128}"),"缺少有效的 Idempotency-Key");
        s.db.queryForObject("SELECT id FROM write_guard WHERE id=1 FOR UPDATE",Integer.class);
        String fingerprint;
        try { fingerprint=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(
            s.json(canonical(body)).getBytes(StandardCharsets.UTF_8))); }
        catch (Exception e) { throw new IllegalStateException(e); }
        var previous=s.db.queryForList("SELECT fingerprint,result FROM command_result WHERE actor=? AND action=? AND idem_key=?",
            user.id(),action,key);
        if (!previous.isEmpty()) {
            conflict(fingerprint.equals(previous.getFirst().get("fingerprint")),"同一幂等键的内容已变化");
            return s.parse(previous.getFirst().get("result").toString());
        }
        var result=command.get();
        s.db.update("INSERT INTO command_result VALUES(?,?,?,?,?)",user.id(),action,key,fingerprint,s.json(result));
        return result;
    }
    static Object canonical(Object input) {
        if (input instanceof Map<?,?> map) {
            var sorted=new TreeMap<String,Object>();
            map.forEach((k,v)->sorted.put(k.toString(),canonical(v)));
            return sorted;
        }
        if (input instanceof List<?> list) return list.stream().map(Business::canonical).toList();
        if (input instanceof Number n) return new BigDecimal(n.toString()).stripTrailingZeros();
        return input;
    }
    static long quantity(Map<String,Object> row,String k) {
        long value=num(row,k); require(value>0 && value<=1_000_000_000L,"数量必须为正且不超过十亿"); return value;
    }
    static void version(Map<String,Object> target, Map<String,Object> input) {
        conflict(num(target,"version")==num(input,"version"),"单据已更新，请重新加载");
    }
    static boolean in(Map<String,Object> row,String... states) {
        return List.of(states).contains(str(row,"status"));
    }
    Map<String,Object> finish(User user, String kind, String action, Map<String,Object> row, String source) {
        s.audit(kind,action,row,user.id(),source);
        return row;
    }
    Map<String,Object> part(User user, Long id, Map<String,Object> input) {
        user.allows("warehouse");
        String code=required(input,"partCode");
        require(s.list("part").stream().noneMatch(x->str(x,"partCode").equalsIgnoreCase(code)
            && !Objects.equals(num(x,"id"),id)),"物料编码已存在");
        long warning=num(input,"warning"),target=num(input,"target");
        require(warning>=0 && target>=warning && target<=1_000_000_000L,"预警线或目标量无效");
        var fields=map("partCode",code,"name",required(input,"name"),"category",str(input,"category"),
            "spec",str(input,"spec"),"unit",required(input,"unit"),"referencePrice",money(input,"referencePrice"),
            "warning",warning,"target",target,"enabled",!Boolean.FALSE.equals(input.get("enabled")));
        if(id!=null) {
            var previous=s.get("part",id); version(previous,input); previous.putAll(fields);
            return finish(user,"part","edit",s.save("part",previous),"manual");
        }
        var row=s.insert("part",null,fields);
        long initial=num(input,"initial");
        require(initial>=0 && initial<=1_000_000_000L,"期初数量无效");
        s.db.update("INSERT INTO stock VALUES(?,0)",num(row,"id"));
        if(initial>0) s.move(num(row,"id"),initial,"opening",num(row,"id"),user.id());
        return finish(user,"part","create",row,"manual");
    }
    Map<String,Object> supplier(User u,Long id,Map<String,Object> in) {
        u.allows("buyer");
        String code=required(in,"code");
        require(s.list("supplier").stream().noneMatch(x->str(x,"code").equalsIgnoreCase(code)
            && !Objects.equals(num(x,"id"),id)),"供应商编码已存在");
        var fields=map("code",code,"name",required(in,"name"),"contact",str(in,"contact"),"enabled",!Boolean.FALSE.equals(in.get("enabled")));
        if(id==null) return finish(u,"supplier","create",s.insert("supplier",null,fields),"manual");
        var row=s.get("supplier",id);version(row,in);row.putAll(fields);
        return finish(u,"supplier","edit",s.save("supplier",row),"manual");
    }
    Map<String,Object> quote(User u,long supplier,Map<String,Object> in) {
        u.allows("buyer");s.get("supplier",supplier);
        long part=num(in,"partId"), days=num(in,"leadDays"); s.get("part",part);
        require(days>=0 && days<=3650,"交货天数无效");
        LocalDate date=date(in,"quotedOn");
        var current=s.list("quote").stream().filter(q->num(q,"supplierId")==supplier && num(q,"partId")==part).findFirst();
        var fields=map("supplierId",supplier,"partId",part,"unitPrice",money(in,"unitPrice"),"leadDays",days,"quotedOn",date.toString());
        if(current.isEmpty()) return finish(u,"quote","create",s.insert("quote",null,fields),"manual");
        var row=current.get();row.putAll(fields);
        return finish(u,"quote","edit",s.save("quote",row),"manual");
    }
    static LocalDate date(Map<String,Object> in,String k) {
        try { return LocalDate.parse(required(in,k)); }
        catch (java.time.DateTimeException e) { throw error(HttpStatus.UNPROCESSABLE_ENTITY,k+" 日期无效"); }
    }
    List<Map<String,Object>> normalize(Map<String,Object> in, boolean price, boolean active) {
        var out=new ArrayList<Map<String,Object>>();
        var seen=new HashSet<Long>();
        for(var line:lines(in)) {
            long id=num(line,"partId");var part=s.get("part",id);
            require(seen.add(id),"同一物料不能重复");
            require(!active || Boolean.TRUE.equals(part.get("enabled")),"物料已停用");
            var item=map("partId",id,"partCode",part.get("partCode"),"name",part.get("name"),
                "unit",part.get("unit"),"spec",part.get("spec"),"quantity",quantity(line,"quantity"));
            if(price) item.put("unitPrice",money(line,"unitPrice").toPlainString());
            out.add(item);
        }
        return out;
    }
    BigDecimal total(List<Map<String,Object>> items) {
        return items.stream().map(x->money(x,"unitPrice").multiply(BigDecimal.valueOf(num(x,"quantity"))))
            .reduce(BigDecimal.ZERO,BigDecimal::add);
    }
    Map<String,Object> issue(User u,Map<String,Object> in) {
        u.allows("warehouse");
        var items=normalize(in,false,false);
        String reference=str(in,"reference");
        require(reference.isEmpty() || s.list("issue").stream().noneMatch(x->reference.equals(str(x,"reference"))),"该销售参考号已出库");
        var row=s.insert("issue",null,map("reference",reference,"lines",items,"actor",u.id(),"createdAt",Instant.now().toString()));
        for(var line:items) s.move(num(line,"partId"),-num(line,"quantity"),"issue",num(row,"id"),u.id());
        return finish(u,"issue","confirm",row,"manual");
    }
    Map<String,Object> prFields(Map<String,Object> input) {
        var items=normalize(input,true,true);
        return map("reason",required(input,"reason"),"dueDate",date(input,"dueDate").toString(),"lines",items,"total",total(items).toPlainString());
    }
    Map<String,Object> createPr(User u,Map<String,Object> in,boolean submit,String source) {
        u.allows("warehouse");
        var row=prFields(in);
        row.putAll(map("owner",u.id(),"status",submit?"PENDING":"DRAFT","revision",submit?1L:0L,"createdAt",Instant.now().toString()));
        return finish(u,"pr",submit?"submit":"draft",s.insert("pr",null,row),source);
    }
    Map<String,Object> prAction(User u,long id,String action,Map<String,Object> in) {
        return prAction(u,id,action,in,"manual");
    }
    Map<String,Object> prAction(User u,long id,String action,Map<String,Object> in,String source) {
        var pr=s.get("pr",id);version(pr,in);
        switch(action) {
            case "approve","reject" -> {
                u.allows("supervisor");conflict(in(pr,"PENDING"),"申请已处理");
                require(!u.id().equals(str(pr,"owner")),"不能审批自己的申请");
                pr.put("status",action.equals("approve")?"APPROVED":"REJECTED");
                pr.put("decisionNote",action.equals("approve")?str(in,"note"):required(in,"note"));
                pr.put("reviewer",u.id());
            }
            case "return" -> {
                u.allows("buyer");conflict(in(pr,"APPROVED"),"仅支持退回已批准申请");
                pr.put("status","WITHDRAWN");pr.put("decisionNote",required(in,"note"));
            }
            default -> {
                u.allows("warehouse");
                if(!u.id().equals(str(pr,"owner"))) throw error(HttpStatus.FORBIDDEN,"只能操作自己的申请");
                if(action.equals("withdraw")) {
                    conflict(in(pr,"PENDING"),"申请已处理");pr.put("status","WITHDRAWN");
                } else {
                    conflict(in(pr,"DRAFT","REJECTED","WITHDRAWN"),"当前申请不可编辑");
                    if(action.equals("cancel")) {
                        pr.put("status","CANCELLED");
                        s.list("po").stream().filter(x->num(x,"prId")==id && in(x,"FROZEN")).findFirst().ifPresent(po->{
                            po.put("status","CLOSED"); finish(u,"po","close-frozen",s.save("po",po),"manual");
                        });
                    } else {
                        pr.putAll(prFields(in));
                        if(action.equals("submit")) {
                            pr.put("status","PENDING");pr.put("revision",num(pr,"revision")+1);
                            pr.remove("reviewer");pr.remove("decisionNote");
                        }
                    }
                }
            }
        }
        return finish(u,"pr",action,s.save("pr",pr),source);
    }
    Map<String,Object> poFields(Map<String,Object> pr,Map<String,Object> in) {
        long supplierId=num(in,"supplierId");
        var supplier=s.get("supplier",supplierId);
        require(Boolean.TRUE.equals(supplier.get("enabled")),"供应商已停用");
        var items=normalize(in,true,true);
        var approved=new HashMap<Long,Long>();
        for(var row:lines(pr)) approved.put(num(row,"partId"),num(row,"quantity"));
        require(items.size()==approved.size(),"采购行必须与批准申请一致");
        for(var row:items) {
            require(num(row,"quantity")<=approved.getOrDefault(num(row,"partId"),0L),"超出批准数量，请退回重审");
            row.put("received",0);row.put("closed",0);
        }
        var amount=total(items);
        require(amount.compareTo(money(pr,"total"))<=0,"超预算，请退回重审");
        return map("prId",num(pr,"id"),"prRevision",num(pr,"revision"),"supplierId",supplierId,
            "supplierName",supplier.get("name"),"deliveryDate",date(in,"deliveryDate").toString(),
            "lines",items,"total",amount.toPlainString(),"status","READY");
    }
    Map<String,Object> createPo(User u,long prId,Map<String,Object> in,String source) {
        u.allows("buyer");
        var pr=s.get("pr",prId);version(pr,in);
        conflict(in(pr,"APPROVED"),"申请未批准或已转单");
        conflict(s.list("po").stream().noneMatch(p->num(p,"prId")==prId),"申请已有订单，请修订原单");
        var row=s.insert("po",prId,poFields(pr,in));
        pr.put("status","CONVERTED");finish(u,"pr","convert",s.save("pr",pr),source);
        return finish(u,"po","create",row,source);
    }
    long remaining(Map<String,Object> line) {
        return num(line,"quantity")-num(line,"received")-num(line,"closed");
    }
    List<Map<String,Object>> inventory() {
        var inbound=new HashMap<Long,Long>();
        for(var po:s.list("po")) if(in(po,"CONFIRMED","PARTIAL"))
            for(var line:lines(po)) inbound.merge(num(line,"partId"),remaining(line),Long::sum);
        var pending=new HashMap<Long,Long>();
        var orders=s.list("po");
        for(var pr:s.list("pr")) if(in(pr,"PENDING","APPROVED"))
            for(var line:lines(pr)) pending.merge(num(line,"partId"),num(line,"quantity"),Long::sum);
        for(var po:orders) if(in(po,"READY","PLACED"))
            for(var line:lines(po)) pending.merge(num(line,"partId"),remaining(line),Long::sum);
        var result=new ArrayList<Map<String,Object>>();
        for(var part:s.list("part")) {
            long id=num(part,"id"),stock=s.stock(id),due=inbound.getOrDefault(id,0L),target=num(part,"target");
            result.add(map("id",id,"currentQuantity",stock,"confirmedOpenQty",due,"pendingDemandQty",pending.getOrDefault(id,0L),
                "suggestedQty",Math.max(0,target-stock-due),"safetyStock",num(part,"warning"),"targetStock",target,
                "warehouseLocation","主仓","partDetail",publicPart(part)));
        }
        return result;
    }
    static Map<String,Object> publicPart(Map<String,Object> part) {
        var safe=new LinkedHashMap<>(part);safe.remove("referencePrice");return safe;
    }
    List<Map<String,Object>> compare(User u,long id) {
        u.allows("buyer","supervisor");
        var pr=s.get("pr",id);var quotes=s.list("quote");var result=new ArrayList<Map<String,Object>>();
        for(var supplier:s.list("supplier")) {
            if(!Boolean.TRUE.equals(supplier.get("enabled"))) continue;
            var items=new ArrayList<Map<String,Object>>();long days=0;var missing=new ArrayList<Object>();
            for(var line:lines(pr)) {
                var q=quotes.stream().filter(x->num(x,"supplierId")==num(supplier,"id") && num(x,"partId")==num(line,"partId")).findFirst();
                if(q.isEmpty()) {missing.add(line.get("name"));continue;}
                var item=new LinkedHashMap<>(line);item.put("unitPrice",q.get().get("unitPrice"));
                item.put("quotedOn",q.get().get("quotedOn"));items.add(item);days=Math.max(days,num(q.get(),"leadDays"));
            }
            LocalDate delivery=LocalDate.now(ZoneId.of("Asia/Shanghai")).plusDays(days);
            boolean available=missing.isEmpty();
            result.add(map("supplierId",supplier.get("id"),"supplierName",supplier.get("name"),"lines",items,
                "missing",missing,"eligible",available&&!delivery.isAfter(date(pr,"dueDate")),
                "deliveryDate",delivery.toString(),"total",available?total(items).toPlainString():null));
        }
        result.sort(Comparator.<Map<String,Object>,Boolean>comparing(x->!Boolean.TRUE.equals(x.get("eligible")))
            .thenComparing(x->x.get("total")==null?new BigDecimal("999999999999999999"):money(x,"total"))
            .thenComparing(x->str(x,"deliveryDate")).thenComparing(x->str(x,"supplierName")));
        return result;
    }
}
