package com.twilight.claims.linked;

import com.google.gson.Gson;
import com.sk89q.worldguard.WorldGuard;
import com.sk89q.worldguard.protection.flags.Flag;
import com.sk89q.worldguard.protection.flags.StringFlag;
import com.sk89q.worldguard.protection.regions.ProtectedRegion;
import com.twilight.claims.api.ClaimOperationException;
import com.twilight.claims.api.linked.LinkedClaimDefinition;
import java.util.*;

/** One persistent WorldGuard flag holds the local association and separate manual trust list. */
public final class LinkedRegions {
    public static final String FLAG_NAME="twilightclaims-linked-clan";
    private static final Gson JSON=new Gson();
    private static final Map<ProtectedRegion,Cached> CACHE=new WeakHashMap<>();
    private static StringFlag flag;
    public record Binding(LinkedClaimDefinition definition,Set<UUID> manualMembers){
        public Binding {Objects.requireNonNull(definition);manualMembers=Set.copyOf(manualMembers);if(manualMembers.size()>512)throw new IllegalArgumentException("At most 512 external trusted players are supported");}
    }
    private record Cached(String encoded,Binding binding){}
    private LinkedRegions(){}
    public static void registerFlag(){
        var registry=WorldGuard.getInstance().getFlagRegistry();Flag<?> existing=registry.get(FLAG_NAME);
        if(existing==null){flag=new StringFlag(FLAG_NAME);registry.register(flag);}
        else if(existing instanceof StringFlag text)flag=text;
        else throw new IllegalStateException("WorldGuard linked claim flag has an incompatible type");
    }
    public static StringFlag flag(){if(flag==null)throw new IllegalStateException("Linked claim flag is not registered");return flag;}
    public static String regionId(UUID instance){return "clan_"+instance.toString().replace("-","");}
    public static boolean isLinkedId(String id){return id!=null&&id.matches("clan_[0-9a-f]{32}");}
    public static boolean isLinked(ProtectedRegion region){return region!=null&&(isLinkedId(region.getId())||region.getFlag(flag())!=null);}
    public static Optional<Binding> read(ProtectedRegion region){
        if(region==null)return Optional.empty();String raw=region.getFlag(flag());
        if(raw==null)return Optional.empty();
        Cached cached=CACHE.get(region);if(cached!=null&&cached.encoded().equals(raw))return Optional.of(cached.binding());
        try {
            if(raw.length()>32768)throw new IllegalArgumentException("Oversized linked claim metadata");
            Binding binding=JSON.fromJson(raw,Binding.class);
            if(binding==null||!binding.definition().regionId().equals(region.getId()))throw new IllegalArgumentException("Linked identity does not match the region");
            CACHE.put(region,new Cached(raw,binding));return Optional.of(binding);
        } catch(RuntimeException invalid){throw new ClaimOperationException(ClaimOperationException.Reason.INVALID_STATE,"Invalid linked claim metadata",invalid);}
    }
    public static Optional<LinkedClaimDefinition> definition(ProtectedRegion region){return read(region).map(Binding::definition);}
    public static String displayName(ProtectedRegion region){return definition(region).map(LinkedClaimDefinition::displayName).orElse("Clan claim");}
    public static void write(ProtectedRegion region,Binding binding){
        String encoded=JSON.toJson(binding);region.setFlag(flag(),encoded);CACHE.put(region,new Cached(encoded,binding));
    }
}
