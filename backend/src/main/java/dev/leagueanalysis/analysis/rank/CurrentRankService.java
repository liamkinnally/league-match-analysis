package dev.leagueanalysis.analysis.rank;

import dev.leagueanalysis.ingestion.riot.adapter.out.riot.RiotHttpTransport;
import dev.leagueanalysis.ingestion.riot.config.RiotProperties;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.Executor;
import java.util.function.LongSupplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

@Service
public final class CurrentRankService {
    private final RankRosterQuery rosters;
    private final RiotProperties properties;
    private final CurrentRankProvider provider;
    private final LongSupplier clock;
    private final ArrayDeque<Long> rankStarts = new ArrayDeque<>();
    private final Map<String,ArrayDeque<Long>> callerRankStarts = new HashMap<>();
    @Autowired public CurrentRankService(RankRosterQuery rosters,RiotProperties properties,CurrentRankProvider provider,Clock clock) {
        this(rosters,properties,provider,clock::millis);
    }
    CurrentRankService(RankRosterQuery rosters,RiotProperties properties,RiotHttpTransport transport,ObjectMapper json,LongSupplier clock,Executor executor) {
        this(rosters,properties,new CurrentRankProvider(null,properties,transport,json,clock,executor),clock);
    }
    private CurrentRankService(RankRosterQuery rosters,RiotProperties properties,CurrentRankProvider provider,LongSupplier clock) {
        this.rosters=rosters;this.properties=properties;this.provider=provider;this.clock=clock;
    }
    Optional<Result> load(String matchId) { return load(matchId,null); }
    public Optional<Result> load(String matchId,String caller) {
        return rosters.load(matchId).map(roster->{
            String queue=switch(roster.queueId()){case 420->"RANKED_SOLO_5x5";case 440->"RANKED_FLEX_SR";default->null;};
            String platform;
            try { platform=dev.leagueanalysis.ingestion.riot.domain.RiotPlatform.fromMatchId(matchId).name(); }
            catch(IllegalArgumentException invalid) { platform=null; }
            var states=new ArrayList<CurrentRankProvider.State>();
            var errors=new ArrayList<String>();
            var now=Instant.ofEpochMilli(clock.getAsLong());boolean needsRefresh=false;
            for(var player:roster.players()) {
                String error=queue==null?"UNSUPPORTED_QUEUE":platform==null?"UNSUPPORTED_PLATFORM":null;
                var state=error==null?provider.peek(platform,player.puuid(),queue):null;
                errors.add(error);states.add(state);
                needsRefresh|=state!=null&&refreshNeeded(state,now);
            }
            boolean admitted=needsRefresh&&(caller==null||admitRankRefresh(caller));
            var players=new ArrayList<PlayerRank>();boolean refreshing=false;
            for(int index=0;index<roster.players().size();index++) {
                var player=roster.players().get(index);var error=errors.get(index);var state=states.get(index);
                if(error!=null){players.add(new PlayerRank(player.participantId(),"unavailable",null,null,null,null,false,false,error));continue;}
                if(admitted&&refreshNeeded(state,now))state=provider.refresh(platform,player.puuid(),queue);
                var v=state.value();
                players.add(new PlayerRank(player.participantId(),v==null?state.refreshing()?"loading":"unavailable":v.status(),
                    v==null?null:v.tier(),v==null?null:v.division(),v==null?null:v.lp(),state.fetchedAt()==null?null:state.fetchedAt().toString(),v!=null,state.stale(),state.error()));
                refreshing|=state.refreshing();
            }
            return new Result(matchId,queue,refreshing,List.copyOf(players));
        });
    }
    private static boolean refreshNeeded(CurrentRankProvider.State state,Instant now) {
        if(state.refreshing()||state.value()!=null&&!state.stale())return false;
        if(state.retryNotBefore()!=null&&state.retryNotBefore().isAfter(now))return false;
        return state.error()==null||!Set.of("MISSING_CREDENTIALS","ACCOUNT_UNAVAILABLE","MISSING_IDENTITY","UNSUPPORTED_PLATFORM")
                .contains(state.error());
    }
    private synchronized boolean admitRankRefresh(String caller) {
        long now=clock.getAsLong(),cutoff=now-60_000;
        while(!rankStarts.isEmpty()&&rankStarts.getFirst()<=cutoff)rankStarts.removeFirst();
        callerRankStarts.values().forEach(times->{while(!times.isEmpty()&&times.getFirst()<=cutoff)times.removeFirst();});
        callerRankStarts.entrySet().removeIf(entry->entry.getValue().isEmpty());
        var callerStarts=callerRankStarts.computeIfAbsent(caller,ignored->new ArrayDeque<>());
        // Eight ten-player batches cap one minute below the 100-entry executor queue.
        if(callerStarts.size()>=1||rankStarts.size()>=8)return false;
        callerStarts.addLast(now);rankStarts.addLast(now);return true;
    }
    public record Result(String matchId,String queueType,boolean refreshing,List<PlayerRank> players) {}
    public record PlayerRank(int participantId,String status,String tier,String division,Integer leaguePoints,String fetchedAt,boolean cached,boolean stale,String error) {}
}
