package com.partserp;

import static com.partserp.Store.*;
import static com.partserp.Business.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.*;
import java.time.Duration;

@RestController
class Api {
    final Business b;
    final Store s;
    final Policies policies;
    final Fulfillment f;
    final RestClient identity;
    final String tenant,toolSecret;
    Api(Business b,Store s,Fulfillment f,Policies policies,@Value("${PARTS_GATE_URL:http://127.0.0.1:18080}") String gate,
        @Value("${PARTS_TENANT:parts}") String tenant,@Value("${PARTS_TOOL_SECRET}") String secret) {
        this.policies=policies;this.b=b;this.s=s;this.f=f;this.tenant=tenant;this.toolSecret=secret;
        if(secret.length()<24) throw new IllegalArgumentException("PARTS_TOOL_SECRET must contain at least 24 characters");
        var factory=new JdkClientHttpRequestFactory(java.net.http.HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build());
        factory.setReadTimeout(Duration.ofSeconds(4));
        identity=RestClient.builder().baseUrl(gate).requestFactory(factory).build();
    }
    @SuppressWarnings("unchecked")
    User authenticate(String auth) {
        if(auth==null || !auth.startsWith("Bearer ags_"))throw error(HttpStatus.UNAUTHORIZED,"请登录");
        Map<String,Object> profile;
        try { profile=identity.get().uri("/identity/me").header("Authorization",auth).retrieve().body(Map.class); }
        catch(HttpClientErrorException e) {
            if(e.getStatusCode().value()==401)throw error(HttpStatus.UNAUTHORIZED,"登录已失效");
            throw error(HttpStatus.SERVICE_UNAVAILABLE,"身份服务暂不可用");
        } catch(RestClientException e) {throw error(HttpStatus.SERVICE_UNAVAILABLE,"身份服务暂不可用");}
        if(profile==null || !tenant.equals(profile.get("tenant")) || str(profile,"user").isEmpty())
            throw error(HttpStatus.FORBIDDEN,"账号未加入 PartsERP 租户");
        String role=str(profile,"role");
        var user=new User(str(profile,"user"),role,role.equals("sysadmin")?List.of():policies.effective(role));
        user.allows("warehouse","buyer","supervisor","sysadmin");
        return user;
    }
    record Change(String role,List<String> permissions,long revision){}
    @GetMapping("/erp-api/v1/permissions")
    Object permissions(@RequestHeader(value="Authorization",required=false) String auth){
        authenticate(auth).allows("sysadmin");
        return policies.all();
    }
    @PostMapping("/erp-api/v1/permissions")
    Object updatePermissions(@RequestHeader(value="Authorization",required=false) String auth,@RequestBody Change change){
        var admin=authenticate(auth);
        admin.allows("sysadmin");
        return policies.save(admin.id(),change.role(),change.permissions(),change.revision());
    }
    @GetMapping("/health")
    Map<String,Object> health() {return map("ok",s.db.queryForObject("SELECT 1",Integer.class)==1);}
    @GetMapping("/erp-api/v1/{section}")
    Object list(@RequestHeader(value="Authorization",required=false) String auth,@PathVariable String section) {
        User u=authenticate(auth);
        if(section.equals("profile")) return map("user",u.id(),"role",u.role(),"permissions",u.permissions());
        u.allows("warehouse","buyer","supervisor");
        switch(section){
            case "parts" -> u.need("catalog");
            case "inventory" -> u.need("inventory");
            case "suppliers","quotes" -> u.need("quotes");
            case "sales-issues" -> u.need("issue");
        }
        return switch(section) {
            case "inventory" -> b.inventory();
            case "parts" -> s.list("part").stream().map(x->u.role().equals("warehouse")||u.prices()?x:publicPart(x)).toList();
            case "suppliers","quotes" -> {u.allows("buyer","supervisor");yield s.list(section.equals("suppliers")?"supplier":"quote");}
            case "requisitions" -> s.list("pr").stream().map(x->prView(u,x)).toList();
            case "orders" -> s.list("po").stream().map(x->Fulfillment.poView(x,u.prices())).toList();
            case "sales-issues" -> {u.allows("warehouse");yield s.list("issue");}
            case "dashboard" -> map("warnings",u.permissions().contains("inventory")?b.inventory().stream().filter(Api::warning).count():null,
                "pending",s.list("pr").stream().filter(r->in(r,"PENDING")).count(),
                "approved",s.list("pr").stream().filter(r->in(r,"APPROVED")).count(),
                "receiving",s.list("po").stream().filter(r->in(r,"CONFIRMED","PARTIAL")).count());
            default -> throw error(HttpStatus.NOT_FOUND,"接口不存在");
        };
    }
    Map<String,Object> prView(User u,Map<String,Object> x) {
        if(u.prices()||u.id().equals(str(x,"owner"))) return x;
        var row=new LinkedHashMap<>(x);row.keySet().removeAll(Set.of("total","owner","reason","reviewer","decisionNote"));
        row.put("lines",lines(x).stream().map(l->{var visible=new LinkedHashMap<>(l);visible.remove("unitPrice");return visible;}).toList());
        return row;
    }
    static boolean warning(Map<String,Object> x) {
        return Boolean.TRUE.equals(((Map<?,?>)x.get("partDetail")).get("enabled")) && num(x,"currentQuantity")<num(x,"safetyStock");
    }
    @GetMapping("/erp-api/v1/inventory/warnings")
    Object warnings(@RequestHeader(value="Authorization",required=false) String auth) {
        authenticate(auth).need("inventory");
        return b.inventory().stream().filter(Api::warning).toList();
    }

    @GetMapping("/erp-api/v1/requisitions/approval-inbox")
    Object approvals(@RequestHeader(value="Authorization",required=false) String auth) {
        return inbox(authenticate(auth));
    }
    Object inbox(User user) {
        user.allows("supervisor");user.need("approve");
        return s.list("pr").stream()
            .filter(pr->in(pr,"PENDING") && !user.id().equals(str(pr,"owner")))
            .toList();
    }

    @GetMapping("/erp-api/v1/requisitions/my-submissions")
    Object mySubmissions(@RequestHeader(value="Authorization",required=false) String auth) {
        return submissions(authenticate(auth));
    }
    Object submissions(User user) {
        return s.db.queryForList("""
            SELECT DISTINCT d.id
            FROM business_document d
            JOIN business_event e ON e.kind='pr' AND e.document_id=d.id
            WHERE d.kind='pr' AND e.action='submit' AND e.source='assistant' AND e.actor=?
              AND JSON_UNQUOTE(JSON_EXTRACT(d.body,'$.owner'))=?
            ORDER BY d.id DESC LIMIT 20
            """,Long.class,user.id(),user.id());
    }

    @GetMapping("/erp-api/v1/requisitions/{id}/submission-status")
    Object submissionStatus(@RequestHeader(value="Authorization",required=false) String auth,@PathVariable long id) {
        return receipt(authenticate(auth),id);
    }
    Object receipt(User user,long id) {
        var pr=s.get("pr",id);
        if(!user.id().equals(str(pr,"owner")))
            throw error(HttpStatus.FORBIDDEN,"只能查看自己的提交回执");
        return map("id",id,"status",pr.get("status"),"decisionNote",str(pr,"decisionNote"));
    }

    @GetMapping("/erp-api/v1/{section}/{id}")
    Object detail(@RequestHeader(value="Authorization",required=false) String auth,@PathVariable String section,@PathVariable long id) {
        var user=authenticate(auth);user.allows("warehouse","buyer","supervisor");
        return switch(section) {
            case "requisitions" -> prView(user,s.get("pr",id));
            case "orders" -> Fulfillment.poView(s.get("po",id),user.prices());
            case "parts" -> {user.need("catalog");yield s.get("part",id);}
            default -> throw error(HttpStatus.NOT_FOUND,"接口不存在");
        };
    }

    @GetMapping("/erp-api/v1/{section}/{id}/{view}")
    Object read(@RequestHeader(value="Authorization",required=false) String auth,@PathVariable String section,
                @PathVariable long id,@PathVariable String view) {
        var u=authenticate(auth);u.allows("warehouse","buyer","supervisor");
        if(section.equals("inventory"))u.need("inventory");
        if(view.equals("comparison"))u.need("quotes");
        if(view.equals("recheck")){u.need("inventory");u.need("order");}
        if(section.equals("inventory")&&view.equals("ledger"))
            return s.db.queryForList("SELECT * FROM stock_ledger WHERE part_id=? ORDER BY id DESC LIMIT 200",id);
        if(section.equals("requisitions")&&view.equals("comparison"))return b.compare(u,id);
        if(section.equals("orders")&&view.equals("recheck")) {u.allows("buyer"); return f.check(s.get("po",id));}
        if(view.equals("history")&&(section.equals("orders")||section.equals("requisitions"))) {
            String kind=section.equals("orders")?"po":"pr";
            if(!u.prices() && (!kind.equals("pr")||!u.id().equals(str(s.get("pr",id),"owner"))))
                return s.db.queryForList("SELECT action,happened_at FROM business_event WHERE kind=? AND document_id=? ORDER BY id DESC",kind,id);
            return s.db.queryForList("SELECT action,actor,source,snapshot,happened_at FROM business_event WHERE kind=? AND document_id=? ORDER BY id DESC",kind,id);
        }
        throw error(HttpStatus.NOT_FOUND,"接口不存在");
    }
    @RequestMapping(path={"/erp-api/v1/{section}","/erp-api/v1/{section}/{id}","/erp-api/v1/{section}/{id}/{action}"},method={RequestMethod.POST,RequestMethod.PUT})
    Map<String,Object> command(@RequestHeader(value="Authorization",required=false) String auth,
        @RequestHeader(value="Idempotency-Key",required=false) String key,@PathVariable String section,
        @PathVariable(required=false) Long id,@PathVariable(required=false) String action,@RequestBody Map<String,Object> input) {
        var u=authenticate(auth);
        // Check current role before replaying a stored result.
        String a=action==null?"":action;
        boolean route=switch(section){
            case "parts" -> a.isEmpty();
            case "suppliers" -> a.isEmpty() || (id!=null && a.equals("quotes"));
            case "sales-issues" -> id==null && a.isEmpty();
            case "previews" -> id!=null && a.equals("confirm");
            case "requisitions" -> id!=null || a.isEmpty();
            case "orders" -> id!=null && !a.isEmpty();
            default -> false;
        };
        if(!route) throw error(HttpStatus.NOT_FOUND,"接口不存在");
        switch(section) {
            case "parts","sales-issues" -> u.allows("warehouse");
            case "suppliers" -> u.allows("buyer");
            case "requisitions" -> u.allows(switch(a){case "approve","reject","assistant-approve"->"supervisor";case "order","return"->"buyer";default->"warehouse";});
            case "orders" -> u.allows(a.equals("receipts")?"warehouse":"buyer");
            case "previews" -> u.allows("warehouse","buyer");
            default -> throw error(HttpStatus.NOT_FOUND,"接口不存在");
        }
        // Check even before replaying an idempotent result or confirming a stale preview.
        String permission=switch(section){
            case "parts" -> "parts.edit";
            case "sales-issues" -> "issue";
            case "suppliers" -> "quotes.edit";
            case "orders" -> a.equals("receipts")?"receive":"order";
            case "requisitions" -> switch(a){
                case "approve","assistant-approve","reject" -> "approve";
                case "order","return" -> "order";
                default -> "request";
            };
            case "previews" -> u.role().equals("warehouse")?"request":"order";
            default -> throw error(HttpStatus.FORBIDDEN,"未知权限");
        };
        u.need(permission);
        if(Set.of("order","quotes.edit").contains(permission))u.need("quotes");
        if(Set.of("issue","parts.edit","receive","order").contains(permission))u.need("inventory");
        if(Set.of("parts.edit","issue","request","order").contains(permission))u.need("catalog");
        if(section.equals("previews") || a.equals("assistant-approve"))
            require(Boolean.TRUE.equals(input.get("confirmed")), "请在确认卡片上明确确认");
        Supplier<Map<String,Object>> handler=switch(section) {
            case "parts" -> ()->b.part(u,id,input);
            case "suppliers" -> ()->a.equals("quotes")?b.quote(u,Objects.requireNonNull(id),input):b.supplier(u,id,input);
            case "sales-issues" -> ()->b.issue(u,input);
            case "requisitions" -> ()->{
                if(id==null)return b.createPr(u,input,Boolean.TRUE.equals(input.get("submit")),"manual");
                if(a.equals("order"))return b.createPo(u,id,input,"manual");
                if(a.equals("assistant-approve"))return b.prAction(u,id,"approve",input,"assistant");
                String step=a.isEmpty()?"edit":a;
                require(Set.of("edit","submit","cancel","approve","reject","return","withdraw").contains(step),"未知申请操作");
                return b.prAction(u,id,step,input);
            };
            case "orders" -> ()->{
                require(id!=null&&Set.of("recheck","place","supplier-confirm","return-for-approval","revise","close","receipts").contains(a),"未知订单操作");
                return f.act(u,id,a.equals("receipts")?"receive":a,input);
            };
            case "previews" -> ()->confirm(u,id);
            default -> throw error(HttpStatus.NOT_FOUND,"接口不存在");
        };
        return b.write(u,section+"/"+id+"/"+a,key,input,handler);
    }
    Map<String,Object> preview(User u,Map<String,Object> input) {
        String action=required(input,"action");
        @SuppressWarnings("unchecked")
        var payload=(Map<String,Object>)input.get("payload");
        require(payload!=null,"缺少方案");
        var summary=proposal(u,action,payload);
        var preview=s.insert("preview",null,map("owner",u.id(),"role",u.role(),"action",action,"payload",payload,
            "summary",summary,"expires",Instant.now().plusSeconds(600).toString()));
        return map("id",preview.get("id"),"summary",summary,"expires",preview.get("expires"));
    }
    Map<String,Object> proposal(User u,String action,Map<String,Object> payload) {
        return switch(action) {
            case "SUBMIT_PR" -> {
                u.allows("warehouse");var result=b.prFields(payload);
                var ids=lines(result).stream().map(x->num(x,"partId")).toList();
                if(u.permissions().contains("inventory"))result.put("inventory",b.inventory().stream().filter(x->ids.contains(num(x,"id"))).toList());yield result;
            }
            case "CREATE_PO" -> {
                u.allows("buyer");var pr=s.get("pr",num(payload,"prId"));
                conflict(in(pr,"APPROVED"),"申请未获批准或已转单");version(pr,payload);
                var result=b.poFields(pr,payload);
                var ids=lines(result).stream().map(x->num(x,"partId")).toList();
                result.put("quoteVersions",s.list("quote").stream().filter(x->num(x,"supplierId")==num(result,"supplierId")&&
                    ids.contains(num(x,"partId"))).map(x->map("id",x.get("id"),"version",x.get("version"))).toList());
                yield result;
            }
            default -> throw error(HttpStatus.UNPROCESSABLE_ENTITY,"助手不能执行此动作");
        };
    }
    @SuppressWarnings("unchecked")
    Map<String,Object> confirm(User u,long id) {
        var preview=s.get("preview",id);
        if(!u.id().equals(str(preview,"owner"))||!u.role().equals(str(preview,"role")))throw error(HttpStatus.FORBIDDEN,"确认人或角色已变化");
        if(preview.get("result") instanceof Map<?,?> previous)return (Map<String,Object>)previous;
        conflict(Instant.now().isBefore(Instant.parse(str(preview,"expires"))),"预览已过期");
        var payload=(Map<String,Object>)preview.get("payload");
        String action=str(preview,"action");
        conflict(canonical(preview.get("summary")).equals(canonical(proposal(u,action,payload))),"库存、报价或单据已更新，请重新预览");
        var row=action.equals("SUBMIT_PR")?b.createPr(u,payload,true,"assistant"):b.createPo(u,num(payload,"prId"),payload,"assistant");
        preview.put("result",row);s.save("preview",preview);return row;
    }
    @SuppressWarnings("unchecked")
    User delegated(String grant,String endpoint) {
        String tool=switch(endpoint){
            case "workflow/submissions" -> "pr_submissions";
            case "workflow/receipt" -> "pr_receipt";
            case "workflow/inbox" -> "approval_inbox";
            case "workflow/compare" -> "quote_compare";
            case "workflow/pr" -> "pr_preview";
            case "workflow/po" -> "po_preview";
            case "parts/search" -> "part_search";
            case "parts/get" -> "part_query";
            case "parts/page" -> "part_page";
            case "inventory/get" -> "inventory_get";
            case "inventory/warning" -> "inventory_warning";
            case "inventory/page" -> "inventory_page";
            case "replenishment/suggest" -> "replenishment_suggest";
            default -> throw error(HttpStatus.FORBIDDEN,"未授权的工具");
        };
        if(grant==null || !grant.startsWith("agd_"))throw error(HttpStatus.UNAUTHORIZED,"缺少委托凭证");
        Map<String,Object> p;
        try {
            p=identity.post().uri("/identity/redeem").header("Authorization","Bearer "+grant)
                .header("X-Parts-Tool",tool).retrieve().body(Map.class);
        } catch(HttpClientErrorException e){
            throw error(e.getStatusCode().value()==401?HttpStatus.UNAUTHORIZED:HttpStatus.FORBIDDEN,"委托不可用");
        } catch(RestClientException e){throw error(HttpStatus.SERVICE_UNAVAILABLE,"委托验证暂不可用");}
        if(p==null || !tenant.equals(p.get("tenant")) || !"parts-erp".equals(p.get("audience")) ||
           !"erp-agent".equals(p.get("actor")) || !tool.equals(p.get("tool")) || str(p,"user").isEmpty())
            throw error(HttpStatus.FORBIDDEN,"委托范围不符");
        String role=str(p,"role");
        var u=new User(str(p,"user"),role,policies.effective(role));
        switch(endpoint) {
            case "workflow/submissions","workflow/receipt","workflow/pr" -> {
                u.allows("warehouse"); u.need("request"); u.need("catalog");
            }
            case "workflow/inbox" -> {u.allows("supervisor"); u.need("approve");}
            case "workflow/compare" -> {u.allows("buyer","supervisor"); u.need("quotes");}
            case "workflow/po" -> {
                u.allows("buyer"); u.need("order"); u.need("inventory"); u.need("quotes"); u.need("catalog");
            }
            default -> {u.need("catalog"); if(!endpoint.startsWith("parts/"))u.need("inventory");}
        }
        return u;
    }

    // The operation fixes both the grant scope and the business action. No commit route here.
    @PostMapping("/internal/parts/api/workflow/{operation}")
    Object workflow(@RequestHeader(value="X-Parts-Delegation",required=false) String grant,
            @RequestHeader(value="Authorization",required=false) String auth,
            @PathVariable String operation,@RequestBody Map<String,Object> args) {
        if(auth==null||!MessageDigest.isEqual(("Bearer "+toolSecret).getBytes(StandardCharsets.UTF_8),auth.getBytes(StandardCharsets.UTF_8)))
            throw error(HttpStatus.UNAUTHORIZED,"服务凭证无效");
        var u=delegated(grant,"workflow/"+operation);
        Object data=switch(operation) {
            case "submissions" -> submissions(u);
            case "receipt" -> receipt(u,num(args,"prId"));
            case "inbox" -> inbox(u);
            case "compare" -> {
                long id=num(args,"prId");
                var pr=s.get("pr",id);
                yield map("pr",prView(u,pr),"choices",b.compare(u,id));
            }
            case "pr","po" -> {
                var input=map("action",operation.equals("pr")?"SUBMIT_PR":"CREATE_PO","payload",args);
                yield b.write(u,"workflow/"+operation,UUID.randomUUID().toString(),input,()->preview(u,input));
            }
            default -> throw error(HttpStatus.FORBIDDEN,"未开放此操作");
        };
        return map("code",200,"message","成功","data",data);
    }
    @GetMapping("/internal/parts/api/{group}/{operation}")
    Object tools(@RequestHeader(value="X-Parts-Delegation",required=false) String grant,
                 @RequestHeader(value="Authorization",required=false) String auth,@PathVariable String group,
                 @PathVariable String operation,@RequestParam Map<String,String> params) {
        if(auth==null || !MessageDigest.isEqual(("Bearer "+toolSecret).getBytes(StandardCharsets.UTF_8),auth.getBytes(StandardCharsets.UTF_8)))
            throw error(HttpStatus.UNAUTHORIZED,"服务凭证无效");
        delegated(grant,group+"/"+operation);
        String name=params.getOrDefault("name",params.getOrDefault("partName","")).toLowerCase(Locale.ROOT);
        List<Map<String,Object>> rows=switch(group+"/"+operation) {
            case "parts/search","parts/page" -> s.list("part").stream().filter(x->Boolean.TRUE.equals(x.get("enabled")))
                .filter(x->(str(x,"name")+" "+str(x,"partCode")).toLowerCase(Locale.ROOT).contains(name))
                .filter(x->!params.containsKey("category")||str(x,"category").equals(params.get("category"))).map(Business::publicPart).toList();
            case "inventory/warning" -> b.inventory().stream().filter(Api::warning).toList();
            case "inventory/page" -> b.inventory().stream().filter(x->x.get("partDetail").toString().toLowerCase(Locale.ROOT).contains(name)).toList();
            case "replenishment/suggest" -> b.inventory().stream().filter(x->params.containsKey("partId")?
                x.get("id").toString().equals(params.get("partId")):warning(x)).toList();
            default -> throw error(HttpStatus.NOT_FOUND,"未开放此工具接口");
        };
        Object data=rows;
        if(operation.equals("page")) {
            int size=Math.max(1,Math.min(100,Integer.parseInt(params.getOrDefault("size","10"))));
            int current=Math.max(1,Integer.parseInt(params.getOrDefault("current","1")));
            int start=(int)Math.min(rows.size(),(long)(current-1)*size);
            data=map("records",rows.subList(start,Math.min(rows.size(),start+size)),"total",rows.size(),
                "size",size,"current",current,"pages",(rows.size()+size-1)/size);
        }
        return map("code",200,"message","成功","data",data);
    }
    @GetMapping("/internal/parts/api/{group}/get/{id}")
    Object toolDetail(@RequestHeader(value="X-Parts-Delegation",required=false) String grant,
                 @RequestHeader(value="Authorization",required=false) String auth,@PathVariable String group,@PathVariable long id) {
        if(auth==null||!MessageDigest.isEqual(("Bearer "+toolSecret).getBytes(StandardCharsets.UTF_8),auth.getBytes(StandardCharsets.UTF_8)))
            throw error(HttpStatus.UNAUTHORIZED,"服务凭证无效");
        delegated(grant,group+"/"+"get");
        Object data=switch(group) {
            case "parts" -> publicPart(s.get("part",id));
            case "inventory" -> b.inventory().stream().filter(x->num(x,"id")==id).findFirst().orElseThrow(()->error(HttpStatus.NOT_FOUND,"库存不存在"));
            default -> throw error(HttpStatus.NOT_FOUND,"接口不存在");
        };
        return map("code",200,"message","成功","data",data);
    }
    @ExceptionHandler(org.springframework.web.server.ResponseStatusException.class)
    ResponseEntity<Map<String,Object>> problem(org.springframework.web.server.ResponseStatusException e) {
        return ResponseEntity.status(e.getStatusCode()).body(map("code",e.getStatusCode().value(),"message",e.getReason()));
    }
    @ExceptionHandler({IllegalArgumentException.class,ClassCastException.class})
    ResponseEntity<Map<String,Object>> invalid(RuntimeException e) {
        return ResponseEntity.badRequest().body(map("code",400,"message","请求字段格式无效"));
    }
}
