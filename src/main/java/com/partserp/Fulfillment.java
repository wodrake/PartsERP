package com.partserp;

import static com.partserp.Store.*;
import static com.partserp.Business.*;
import java.time.Instant;
import java.util.*;
import org.springframework.stereotype.Component;

@Component
class Fulfillment {
    final Store s;
    final Business b;
    Fulfillment(Store s,Business b) {this.s=s;this.b=b;}

    Map<String,Object> check(Map<String,Object> po) {
        var stock=new HashMap<Long,Map<String,Object>>();
        b.inventory().forEach(i->stock.put(num(i,"id"),i));
        var values=new ArrayList<Map<String,Object>>();
        for(var line:lines(po)) {
            var row=stock.get(num(line,"partId"));
            values.add(map("partId",line.get("partId"),"currentQuantity",row.get("currentQuantity"),
                "confirmedOpenQty",row.get("confirmedOpenQty"),"suggestedQty",row.get("suggestedQty"),
                "quantity",line.get("quantity")));
        }
        return map("lines",values);
    }
    Map<String,Object> act(User u,long id,String action,Map<String,Object> in) {
        u.allows(action.equals("receive")?"warehouse":"buyer");
        var po=s.get("po",id);version(po,in);
        var pr=s.get("pr",num(po,"prId"));
        switch(action) {
            case "recheck" -> {
                conflict(in(po,"READY"),"订单不在待下单状态");
                if(in.containsKey("lines")) {
                    var amended=b.poFields(pr,map("supplierId",po.get("supplierId"),"deliveryDate",po.get("deliveryDate"),"lines",in.get("lines")));
                    var prior=new HashMap<Long,Long>();
                    lines(po).forEach(row->prior.put(num(row,"partId"),num(row,"quantity")));
                    for(var row:lines(amended)) require(num(row,"quantity")<=prior.get(num(row,"partId")),"复核仅允许调低数量");
                    po.putAll(amended);
                } else {
                    b.poFields(pr,po);
                }
                var snapshot=check(po);
                boolean above=lines(snapshot).stream().anyMatch(x->num(x,"quantity")>num(x,"suggestedQty"));
                snapshot.put("reason",above?required(in,"note"):str(in,"note"));
                snapshot.put("at",Instant.now().toString());
                po.put("recheck",snapshot);
            }
            case "place" -> {
                conflict(in(po,"READY") && po.containsKey("recheck"),"请先完成下单复核");
                // This action records an external fact against the last reviewed version.
                po.put("reference",required(in,"reference"));po.put("placedAt",Instant.now().toString());
                po.put("liveDifference",!Objects.equals(((Map<?,?>)po.get("recheck")).get("lines"),check(po).get("lines")));
                po.put("status","PLACED");
            }
            case "supplier-confirm" -> {
                conflict(in(po,"PLACED"),"须先登记对外下单");
                po.put("promisedDate",date(in,"promisedDate").toString());
                po.put("confirmedAt",Instant.now().toString());po.put("status","CONFIRMED");
            }
            case "return-for-approval" -> {
                conflict(in(po,"READY"),"只有尚未下单的订单可退回重审");
                po.put("status","FROZEN");po.remove("recheck");
                pr.put("status","WITHDRAWN");pr.put("decisionNote",required(in,"note"));
                b.finish(u,"pr","return-for-approval",s.save("pr",pr),"manual");
            }
            case "revise" -> {
                conflict(in(po,"FROZEN")&&in(pr,"APPROVED"),"原申请须重新审批");
                conflict(num(pr,"version")==num(in,"prVersion"),"申请已更新");
                po.putAll(b.poFields(pr,in));po.remove("recheck");
                pr.put("status","CONVERTED");b.finish(u,"pr","convert-revised",s.save("pr",pr),"manual");
            }
            case "close" -> {
                conflict(in(po,"READY","PLACED","CONFIRMED","PARTIAL"),"此订单不能关闭");
                po.put("closeNote",required(in,"note"));
                if(!in(po,"READY")) po.put("cancellationReference",required(in,"reference"));
                for(var line:lines(po))line.put("closed",num(line,"closed")+b.remaining(line));
                po.put("status","CLOSED");
            }
            case "receive" -> { return receive(u,po,in); }
            default -> throw new IllegalArgumentException(action);
        }
        return b.finish(u,"po",action,s.save("po",po),"manual");
    }
    Map<String,Object> receive(User u,Map<String,Object> po,Map<String,Object> in) {
        conflict(in(po,"CONFIRMED","PARTIAL"),"当前订单不可收货");
        long id=num(po,"id");String ref=required(in,"reference");
        conflict(s.list("receipt").stream().noneMatch(r->num(r,"poId")==id && ref.equals(str(r,"reference"))),"该送货凭据已收货");
        var received=b.normalize(in,false,false);var outstanding=new HashMap<Long,Map<String,Object>>();
        for(var line:lines(po)) outstanding.put(num(line,"partId"),line);
        for(var line:received) {
            var item=outstanding.get(num(line,"partId"));long qty=num(line,"quantity");
            require(item!=null && qty<=b.remaining(item),"收货物料不符或超过剩余数量");
            item.put("received",num(item,"received")+qty);
        }
        var receipt=s.insert("receipt",null,map("reference",ref,"poId",id,"lines",received,
            "receivedAt",Instant.now().toString(),"actor",u.id()));
        for(var line:received)s.move(num(line,"partId"),num(line,"quantity"),"receipt",num(receipt,"id"),u.id());
        po.put("status",lines(po).stream().allMatch(x->b.remaining(x)==0)?"COMPLETED":"PARTIAL");
        b.finish(u,"po","receive",s.save("po",po),"manual");
        b.finish(u,"receipt","create",receipt,"manual");
        return map("id",receipt.get("id"),"order",poView(po,false));
    }
    static Map<String,Object> poView(Map<String,Object> po,boolean price) {
        if(price)return po;
        var copy=new LinkedHashMap<>(po);
        copy.keySet().removeAll(Set.of("total","recheck","supplierId","supplierName","liveDifference"));
        copy.put("lines",lines(po).stream().map(x->{var line=new LinkedHashMap<>(x);line.remove("unitPrice");return line;}).toList());
        return copy;
    }
}
