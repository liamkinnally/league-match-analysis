package dev.leagueanalysis.analysis.rank;

import static org.assertj.core.api.Assertions.assertThat;
import java.net.http.HttpHeaders;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import dev.leagueanalysis.ingestion.riot.adapter.out.riot.RiotHttpTransport;
import dev.leagueanalysis.ingestion.riot.config.RiotProperties;
import tools.jackson.databind.ObjectMapper;

class CurrentRankServiceTest {
    final AtomicLong now = new AtomicLong(1_000_000);
    final ArrayDeque<Runnable> pending = new ArrayDeque<>();
    final List<java.net.http.HttpRequest> requests = new ArrayList<>();
    int status = 200;
    String body = "[]";
    Map<String,List<String>> headers = Map.of();
    String key = "secret-test-key";
    RankRosterQuery query = id -> id.equals("missing") ? Optional.empty() : Optional.of(
            new RankRosterQuery.Roster(id, id.startsWith("OTHER") ? 450 : 420,
                    List.of(new RankRosterQuery.Player(1,"private-test-puuid"))));
    CurrentRankService service() {
        RiotHttpTransport transport = (request, timeout, bytes) -> {
            requests.add(request);
            return new RiotHttpTransport.Response(status, HttpHeaders.of(headers,(a,b)->true),body.getBytes(StandardCharsets.UTF_8));
        };
        return new CurrentRankService(query, new RiotProperties(key,"AMERICAS","NA1",420,10000,
                Duration.ofSeconds(1),Duration.ofSeconds(2),Duration.ofSeconds(1)), transport,
                new ObjectMapper(),now::get,pending::add);
    }
    void drain() { while (!pending.isEmpty()) pending.remove().run(); }
    @Test void rateLimitedKoreaCannotBlockOtherPlatformsRankLookups() {
        status=429; headers=Map.of("Retry-After",List.of("120"));
        var service=service(); service.load("KR_1"); drain();
        status=200; body="[]";
        for(String platform:List.of("NA1","EUW1","EUN1")) {
            service.load(platform+"_1"); drain();
            assertThat(service.load(platform+"_1").orElseThrow().players().getFirst().status()).isEqualTo("unranked");
        }
        assertThat(service.load("KR_1").orElseThrow().players().getFirst().error()).isEqualTo("RATE_LIMITED");
        assertThat(requests).extracting(request -> request.uri().getHost())
                .containsExactly("kr.api.riotgames.com","na1.api.riotgames.com","euw1.api.riotgames.com","eun1.api.riotgames.com");
    }

    @Test void soloAndFlexShareOneProviderResponseAndRefresh() {
        query=id -> Optional.of(new RankRosterQuery.Roster(id,id.equals("NA1_2") ? 440 : 420,
                List.of(new RankRosterQuery.Player(1,"private-test-puuid"))));
        body="[{\"queueType\":\"RANKED_SOLO_5x5\",\"tier\":\"GOLD\",\"rank\":\"II\",\"leaguePoints\":42,\"wins\":12,\"losses\":8},{\"queueType\":\"RANKED_FLEX_SR\",\"tier\":\"SILVER\",\"rank\":\"I\",\"leaguePoints\":19,\"wins\":3,\"losses\":2}]";
        var service=service();
        service.load("NA1_1"); service.load("NA1_2");
        assertThat(pending).hasSize(1); drain();
        assertThat(requests).hasSize(1);
        assertThat(service.load("NA1_1").orElseThrow().players().getFirst().tier()).isEqualTo("GOLD");
        assertThat(service.load("NA1_2").orElseThrow().players().getFirst().tier()).isEqualTo("SILVER");
    }
    @Test void queuedPlayersShareAuthenticationFailureAndItsExactBackoff() {
        var roster = java.util.stream.IntStream.rangeClosed(1, 10)
                .mapToObj(id -> new RankRosterQuery.Player(id, "private-test-" + id)).toList();
        query = id -> Optional.of(new RankRosterQuery.Roster(id, 420,
                id.equals("NA1_3") ? List.of(new RankRosterQuery.Player(1, "private-new-player")) : roster));
        status = 403;
        var service = service();
        service.load("NA1_1");
        assertThat(pending).hasSize(10);
        drain();
        assertThat(requests).hasSize(1);
        assertThat(service.load("NA1_1").orElseThrow().players()).allSatisfy(player -> {
            assertThat(player.status()).isEqualTo("unavailable");
            assertThat(player.error()).isEqualTo("AUTH_UNAVAILABLE");
        });
        assertThat(service.load("NA1_3").orElseThrow().players().getFirst().error())
                .isEqualTo("AUTH_UNAVAILABLE");
        now.addAndGet(59_999);
        service.load("NA1_1");
        assertThat(pending).isEmpty();
        now.incrementAndGet();
        status = 200;
        service.load("NA1_1");
        assertThat(pending).hasSize(10);
        drain();
        assertThat(requests).hasSize(11);
        assertThat(service.load("NA1_1").orElseThrow().players())
                .allSatisfy(player -> assertThat(player.status()).isEqualTo("unranked"));
    }

    @Test void flexSelectsOnlyFlexAndExecutorSaturationReturnsUnavailable() {
        query=id -> Optional.of(new RankRosterQuery.Roster(id,440,List.of(new RankRosterQuery.Player(1,"private-test-puuid"))));
        body="[{\"queueType\":\"RANKED_FLEX_SR\",\"tier\":\"EMERALD\",\"rank\":\"III\",\"leaguePoints\":17}]";
        var service=service();service.load("NA1_1");drain();
        var result=service.load("NA1_1").orElseThrow();
        assertThat(result.queueType()).isEqualTo("RANKED_FLEX_SR");
        assertThat(result.players().getFirst().tier()).isEqualTo("EMERALD");
        var saturated=new CurrentRankService(query,new RiotProperties(key,"AMERICAS","NA1",420,10000,
                Duration.ofSeconds(1),Duration.ofSeconds(1),Duration.ofSeconds(1)),
                (request,timeout,bytes) -> { throw new AssertionError("Must not send"); }, new ObjectMapper(),now::get,
                task -> { throw new java.util.concurrent.RejectedExecutionException(); });
        assertThat(saturated.load("NA1_1").orElseThrow().players().getFirst().status()).isEqualTo("unavailable");
        assertThat(saturated.load("NA1_1").orElseThrow().refreshing()).isFalse();
    }
    @Test void simultaneousRequestsShareOneInFlightLookup() throws Exception {
        var service=service();
        try(var callers=java.util.concurrent.Executors.newFixedThreadPool(8)) {
            var calls=new ArrayList<java.util.concurrent.Callable<CurrentRankService.Result>>();
            for(int i=0;i<30;i++) calls.add(() -> service.load("NA1_1").orElseThrow());
            for(var result:callers.invokeAll(calls)) assertThat(result.get().refreshing()).isTrue();
        }
        assertThat(pending).hasSize(1);drain();assertThat(requests).hasSize(1);
    }
    @Test void limitsBurstRequestsAcrossDifferentPlayers() {
        query=id -> Optional.of(new RankRosterQuery.Roster(id,420,List.of(new RankRosterQuery.Player(1,id))));
        var service=service();
        for(int i=0;i<12;i++) service.load("NA1_"+i);
        drain();
        assertThat(requests).hasSize(10);
        assertThat(service.load("NA1_11").orElseThrow().players().getFirst().status()).isEqualTo("unavailable");
    }
    @Test void staleRankSurvivesFailureAndHttpDateRetryAfterIsRespected() {
        body="[{\"queueType\":\"RANKED_SOLO_5x5\",\"tier\":\"MASTER\",\"rank\":\"I\",\"leaguePoints\":42}]";
        var service=service();service.load("NA1_1");drain();now.addAndGet(360_000);
        status=429;headers=Map.of("Retry-After",List.of(java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME.format(
                java.time.Instant.ofEpochMilli(now.get()+120_000).atZone(java.time.ZoneOffset.UTC))));
        service.load("NA1_1");drain();
        var player=service.load("NA1_1").orElseThrow().players().getFirst();
        assertThat(player.status()).isEqualTo("ranked");assertThat(player.stale()).isTrue();
        assertThat(player.error()).isEqualTo("RATE_LIMITED");
        now.addAndGet(60_000);service.load("NA1_1");drain();assertThat(requests).hasSize(2);
    }
    @Test void rankedIsQueueSpecificAndCachedWithSingleFlightAndExpiry() {
        body="[{\"queueType\":\"RANKED_SOLO_5x5\",\"tier\":\"GOLD\",\"rank\":\"II\",\"leaguePoints\":42}]";
        var service=service();
        assertThat(service.load("NA1_1").orElseThrow().refreshing()).isTrue();
        service.load("NA1_1"); assertThat(pending).hasSize(1); drain();
        var player=service.load("NA1_1").orElseThrow().players().getFirst();
        assertThat(player.status()).isEqualTo("ranked"); assertThat(player.tier()).isEqualTo("GOLD");
        assertThat(player.cached()).isTrue(); assertThat(player.stale()).isFalse();
        assertThat(requests).hasSize(1);
        assertThat(requests.getFirst().uri().toString()).isEqualTo("https://na1.api.riotgames.com/lol/league/v4/entries/by-puuid/private-test-puuid");
        now.addAndGet(Duration.ofMinutes(6).toMillis());
        assertThat(service.load("NA1_1").orElseThrow().players().getFirst().stale()).isTrue();
        drain(); assertThat(requests).hasSize(2);
    }
    @Test void onlySuccessfulValidEmptyOrWrongQueueMeansUnranked() {
        for (var response : List.of("[]", "[{\"queueType\":\"RANKED_FLEX_SR\",\"tier\":\"GOLD\",\"rank\":\"II\",\"leaguePoints\":42}]")) {
            body=response; var service=service(); service.load("NA1_1");drain();
            assertThat(service.load("NA1_1").orElseThrow().players().getFirst().status()).isEqualTo("unranked");
        }
    }
    @Test void authMalformedAndMissingKeyAreUnavailableAndRedacted() {
        for(var response : List.of("{}", "broken", "[{}]", "[{\"queueType\":\"RANKED_FLEX_SR\"}]", "[{\"queueType\":\"RANKED_SOLO_5x5\",\"tier\":\"SECRET\"}]")) {
            body=response;var service=service();service.load("NA1_1");drain();
            assertThat(service.load("NA1_1").orElseThrow().players().getFirst().status()).isEqualTo("unavailable");
        }
        body="secret-test-key private-test-puuid";status=403;var service=service();service.load("NA1_1");drain();
        var result=service.load("NA1_1").orElseThrow();
        assertThat(result.players().getFirst().status()).isEqualTo("unavailable");
        assertThat(new ObjectMapper().writeValueAsString(result)).doesNotContain(key,"private-test-puuid");
        key="";var noKey=service();assertThat(noKey.load("NA1_1").orElseThrow().players().getFirst().status()).isEqualTo("unavailable");
    }
    @Test void retryAfterPreventsAdditionalCallsAndUnsupportedAndMissingDoNotCallRiot() {
        status=429; headers=Map.of("Retry-After",List.of("120")); var service=service();service.load("NA1_1");drain();
        now.addAndGet(60_000);service.load("NA1_1");drain();assertThat(requests).hasSize(1);
        now.addAndGet(61_000);service.load("NA1_1");drain();assertThat(requests).hasSize(2);
        assertThat(service.load("missing")).isEmpty();
        assertThat(service.load("OTHER_1").orElseThrow().queueType()).isNull();
        assertThat(service.load("ZZ1_1").orElseThrow().players().getFirst().status()).isEqualTo("unavailable");
    }

    @Test void exhaustedCallerLeavesRankCapacityForAnotherCaller() {
        query=id->Optional.of(new RankRosterQuery.Roster(id,420,java.util.stream.IntStream.rangeClosed(1,10)
                .mapToObj(player->new RankRosterQuery.Player(player,id+"-"+player)).toList()));
        var service=service();
        var retryAt = Instant.ofEpochMilli(now.get()).plusSeconds(60);
        assertThat(service.load("NA1_1","caller:a").orElseThrow().refreshing()).isTrue();
        var deferred = service.load("NA1_2","caller:a").orElseThrow();
        assertThat(deferred.refreshing()).isFalse();
        var wire = new ObjectMapper().valueToTree(deferred);
        assertThat(wire.path("retryAfterMs").isIntegralNumber()).isTrue();
        assertThat(wire.path("retryAfterMs").longValue()).isEqualTo(60_000);
        assertThat(service.load("NA1_4","caller:b").orElseThrow().refreshing()).isTrue();
        assertThat(pending).hasSize(20);
        now.set(retryAt.toEpochMilli() - 1);
        var beforeRetry = service.load("NA1_2","caller:a").orElseThrow();
        assertThat(beforeRetry.refreshing()).isFalse();
        assertThat(beforeRetry.retryAfterMs()).isEqualTo(1L);
        now.incrementAndGet();
        var recovered = service.load("NA1_2","caller:a").orElseThrow();
        assertThat(recovered.refreshing()).isTrue();
        assertThat(recovered.retryAfterMs()).isNull();
    }

    @Test void globalRankAdmissionLeavesExecutorReserve() {
        query=id->Optional.of(new RankRosterQuery.Roster(id,420,java.util.stream.IntStream.rangeClosed(1,10)
                .mapToObj(player->new RankRosterQuery.Player(player,id+"-"+player)).toList()));
        var service=service();
        var firstStart = Instant.ofEpochMilli(now.get());
        for(int caller=0;caller<8;caller++) {
            assertThat(service.load("NA1_"+caller,"caller:"+caller).orElseThrow().refreshing()).isTrue();
            now.addAndGet(1_000);
        }
        var deferred = service.load("NA1_9","caller:9").orElseThrow();
        assertThat(deferred.refreshing()).isFalse();
        var bothLimits = service.load("NA1_9","caller:7").orElseThrow();
        assertThat(deferred.retryAfterMs()).isEqualTo(52_000L);
        assertThat(bothLimits.retryAfterMs()).isEqualTo(59_000L);
        assertThat(pending).hasSize(80);
        now.set(firstStart.plusSeconds(60).toEpochMilli());
        assertThat(service.load("NA1_9","caller:9").orElseThrow().refreshing()).isTrue();
    }

    @Test void cachedRanksRemainReadableAfterCallerAdmissionIsExhausted() {
        query=id->Optional.of(new RankRosterQuery.Roster(id,420,List.of(new RankRosterQuery.Player(1,id))));
        body="[{\"queueType\":\"RANKED_SOLO_5x5\",\"tier\":\"GOLD\",\"rank\":\"II\",\"leaguePoints\":42}]";
        var service=service();
        service.load("NA1_1","caller:a");drain();
        assertThat(service.load("NA1_2","caller:a").orElseThrow().refreshing()).isFalse();
        var result=service.load("NA1_1","caller:a").orElseThrow();
        assertThat(result.retryAfterMs()).isNull();
        var cached=result.players().getFirst();
        assertThat(cached.tier()).isEqualTo("GOLD");
        assertThat(cached.cached()).isTrue();
        assertThat(pending).isEmpty();
    }
}
