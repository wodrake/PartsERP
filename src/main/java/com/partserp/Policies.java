package com.partserp;

import static com.partserp.Store.*;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class Policies {
    // Editable within the existing separation of duties. No policy can grant admin access.
    static final Map<String,List<String>> LIMITS=Map.of(
        "warehouse",List.of("catalog","inventory","parts.edit","issue","request","receive"),
        "buyer",List.of("catalog","inventory","quotes","quotes.edit","order"),
        "supervisor",List.of("catalog","inventory","quotes","approve"));
    final Store s;
    Policies(Store s){this.s=s;}
    record Policy(String role,List<String> available,List<String> permissions,long revision,String editor){}
    Policy get(String role){
        if(!LIMITS.containsKey(role)) throw error(HttpStatus.FORBIDDEN,"未知岗位");
        return s.db.queryForObject("SELECT permissions,revision,changed_by FROM role_policy WHERE role_id=?",
            (rs,i)->new Policy(role,LIMITS.get(role),Arrays.stream(rs.getString(1).split(","))
                .filter(LIMITS.get(role)::contains).toList(),rs.getLong(2),rs.getString(3)),role);
    }
    List<String> effective(String role){
        var result=new ArrayList<>(get(role).permissions());
        if(!result.contains("catalog"))result.removeAll(List.of("inventory","request","quotes.edit"));
        if(!result.contains("inventory"))result.removeAll(List.of("parts.edit","issue","order","receive"));
        if(!result.contains("quotes"))result.removeAll(List.of("order","quotes.edit"));
        return result;
    }
    List<Policy> all(){return List.of(get("warehouse"),get("buyer"),get("supervisor"));}
    @Transactional
    public Policy save(String actor,String role,List<String> grants,long revision) {
        require(role!=null,"请选择岗位");
        var options=LIMITS.get(role);
        require(options!=null && grants!=null && grants.stream().allMatch(x->x!=null && options.contains(x)),"超出岗位可用权限");
        var ordered=options.stream().filter(grants::contains).toList();
        String value=String.join(",",ordered);
        s.db.queryForObject("SELECT id FROM write_guard WHERE id=1 FOR UPDATE",Integer.class);
        int count=s.db.update("UPDATE role_policy SET permissions=?,revision=revision+1,changed_by=? WHERE role_id=? AND revision=?",
            value,actor,role,revision);
        conflict(count==1,"岗位权限已更新，请刷新后重新选择");
        s.db.update("INSERT INTO policy_change(role_id,revision,actor,permissions) VALUES(?,?,?,?)",role,revision+1,actor,value);
        return get(role);
    }
}
