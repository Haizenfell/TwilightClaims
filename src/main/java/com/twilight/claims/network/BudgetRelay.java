package com.twilight.claims.network;

import com.twilight.claims.api.ClaimPoints;
import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.*;

final class BudgetRelay {
    private final NetworkClaimsService api;
    private final DataSource source;
    private final ConcurrentMap<UUID,CompletableFuture<ClaimPoints>> pending=new ConcurrentHashMap<>();
    private long nextCleanup;

    BudgetRelay(NetworkClaimsService api,DataSource source) {
        this.api=api; this.source=source;
    }

    CompletionStage<ClaimPoints> request(UUID owner) {
        CompletableFuture<ClaimPoints> response=new CompletableFuture<>();
        var existing=pending.putIfAbsent(owner,response);
        if (existing!=null) return existing.copy();
        response.whenComplete((v,e) -> pending.remove(owner,response));
        if (pending.size()>api.settings.queueCapacity()) {
            response.completeExceptionally(new RejectedExecutionException());
            return response;
        }
        UUID id=UUID.randomUUID();
        api.query(() -> {
            api.host.available();
            try (var c=source.getConnection(); var insert=statement(c,
                    "INSERT INTO twclaims_budget_requests(request_id,owner_id,expires_at) VALUES(?,?,TIMESTAMPADD(SECOND,5,CURRENT_TIMESTAMP(3)))",
                    id,owner)) { insert.executeUpdate(); }
            catch (SQLException e) { throw new CompletionException(e); }
            return true;
        }).whenComplete((v,e) -> {
            if (e!=null) response.completeExceptionally(e);
            else poll(id,response,System.nanoTime()+TimeUnit.SECONDS.toNanos(5));
        });
        return response.copy();
    }

    private void poll(UUID id,CompletableFuture<ClaimPoints> response,long deadline) {
        if (response.isDone()) return;
        if (api.closed || System.nanoTime()>=deadline) {
            response.completeExceptionally(new IllegalStateException("POINTS_UNAVAILABLE")); return;
        }
        api.query(() -> {
            api.host.available();
            try (var c=source.getConnection(); var q=statement(c,
                    "SELECT purchased,hours,rate FROM twclaims_budget_requests r JOIN twclaims_nodes n ON n.server_id=r.responder AND n.boot=r.boot WHERE request_id=? AND n.lease_until>CURRENT_TIMESTAMP(3) AND expires_at>CURRENT_TIMESTAMP(3)",id);
                 var rows=q.executeQuery()) {
                if (!rows.next()) return null;
                int purchased=rows.getInt(1), hours=rows.getInt(2), rate=rows.getInt(3);
                return new ClaimPoints(0,purchased+(long)hours*rate,purchased,hours,rate);
            } catch (SQLException e) { throw new CompletionException(e); }
        }).whenComplete((quote,error) -> {
            if (error!=null) response.completeExceptionally(error);
            else if (quote!=null) response.complete(quote);
            else CompletableFuture.delayedExecutor(200,TimeUnit.MILLISECONDS).execute(() -> poll(id,response,deadline));
        });
    }

    void respond(List<UUID> online, ClaimStore.Node node) throws SQLException {
        try (Connection c=source.getConnection()) {
            if (System.nanoTime()>=nextCleanup) {
                try (var cleanup=statement(c,"DELETE FROM twclaims_budget_requests WHERE expires_at<CURRENT_TIMESTAMP(3) ORDER BY expires_at LIMIT 1024")) { cleanup.executeUpdate(); }
                nextCleanup=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
            }
            if (online.isEmpty()) return;
            String keys=String.join(",",Collections.nCopies(online.size(),"?"));
            Map<UUID,UUID> requests=new HashMap<>();
            try (var q=statement(c,"SELECT request_id,owner_id FROM twclaims_budget_requests WHERE owner_id IN ("+keys+") AND responder IS NULL AND expires_at>CURRENT_TIMESTAMP(3) LIMIT 256",online.toArray()); var rows=q.executeQuery()) {
                while(rows.next()) requests.put(UUID.fromString(rows.getString(1)),UUID.fromString(rows.getString(2)));
            }
            for(var entry:requests.entrySet()) {
                ClaimPoints quote=api.freshBudget(entry.getValue());
                if (quote==null) continue;
                try(var update=statement(c,"UPDATE twclaims_budget_requests SET responder=?,boot=?,purchased=?,hours=?,rate=? WHERE request_id=? AND responder IS NULL AND expires_at>CURRENT_TIMESTAMP(3)",
                        node.server(),node.boot(),quote.purchased(),quote.hoursPlayed(),quote.perHour(),entry.getKey())) {
                    update.executeUpdate();
                }
            }
        }
    }

    private PreparedStatement statement(Connection c,String sql,Object... values) throws SQLException {
        var q=c.prepareStatement(sql);
        q.setQueryTimeout(api.settings.queryTimeout());
        for(int i=0;i<values.length;i++) q.setObject(i+1,values[i] instanceof UUID id ? id.toString() : values[i]);
        return q;
    }
}
