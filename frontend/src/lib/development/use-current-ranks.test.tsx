import { render, renderHook, waitFor, act } from "@testing-library/react";
import { afterEach, expect, it, vi } from "vitest";
import { AverageRank, RankDetails } from "../../components/match-development/ranks";
import { useCurrentRanks } from "./use-current-ranks";
import { parseCurrentRanks, parseMatchDevelopment } from "./response-guards";
import { developmentFixture } from "../../test/match-development-fixture";

afterEach(() => {
  vi.unstubAllGlobals();
  vi.useRealTimers();
});
const body = {
  matchId: "NA1_test",
  queueType: "RANKED_SOLO_5x5",
  refreshing: false,
  players: [
    {
      participantId: 1,
      status: "ranked",
      tier: "GOLD",
      division: "II",
      cached: true,
      stale: false,
    },
  ],
};
it("loads cached verified ranks for the correct queue and roster", async () => {
  vi.stubGlobal("fetch", vi.fn().mockResolvedValue(Response.json(body)));
  const { result } = renderHook(() =>
    useCurrentRanks("NA1_test", 420, [1, 2], false),
  );
  expect(result.current.players[0].status).toBe("loading");
  await waitFor(() => expect(result.current.players[0].status).toBe("ranked"));
  expect(result.current.players[0].cached).toBe(true);
  expect(result.current.players[1].status).toBe("unavailable");
});
it("never treats a failed lookup or different queue as unranked", async () => {
  vi.stubGlobal(
    "fetch",
    vi
      .fn()
      .mockResolvedValue(
        Response.json({ ...body, queueType: "RANKED_FLEX_SR" }),
      ),
  );
  const { result } = renderHook(() =>
    useCurrentRanks("NA1_test", 420, [1], false),
  );
  await waitFor(() =>
    expect(result.current.players[0].status).toBe("unavailable"),
  );
});
it("does not query synthetic matches or unsupported queues", () => {
  const fetcher = vi.fn();
  vi.stubGlobal("fetch", fetcher);
  const one = renderHook(() => useCurrentRanks("NA1_test", 420, [1], true));
  const two = renderHook(() => useCurrentRanks("NA1_test", 450, [1], false));
  expect(one.result.current.players[0].status).toBe("unavailable");
  expect(two.result.current.refreshing).toBe(false);
  expect(fetcher).not.toHaveBeenCalled();
});
it("polls loading responses and preserves confirmed unranked as distinct from unavailable", async () => {
  vi.useFakeTimers();
  vi.stubGlobal(
    "fetch",
    vi
      .fn()
      .mockResolvedValueOnce(
        Response.json({
          ...body,
          refreshing: true,
          players: [{ participantId: 1, status: "loading" }],
        }),
      )
      .mockResolvedValueOnce(
        Response.json({
          ...body,
          players: [{ participantId: 1, status: "unranked", cached: true }],
        }),
      ),
  );
  const { result } = renderHook(() =>
    useCurrentRanks("NA1_test", 420, [1], false),
  );
  await act(() => vi.advanceTimersByTimeAsync(1001));
  expect(result.current.players[0].status).toBe("unranked");
  expect(result.current.refreshing).toBe(false);
});
it("rejects duplicate rank identities and malformed rich development fields", () => {
  expect(() =>
    parseCurrentRanks({ ...body, players: [body.players[0], body.players[0]] }),
  ).toThrow("INVALID_CURRENT_RANKS_RESPONSE");
  expect(() =>
    parseMatchDevelopment({
      ...developmentFixture,
      teams: [
        {
          teamId: 100,
          win: false,
          kills: null,
          deaths: null,
          assists: null,
          goldEarned: null,
          objectives: { dragon: "0" },
        },
      ],
    }),
  ).toThrow("INVALID_MATCH_DEVELOPMENT_RESPONSE");
  const data = parseMatchDevelopment({
    ...developmentFixture,
    teams: [
      {
        teamId: 100,
        win: false,
        kills: null,
        deaths: null,
        assists: null,
        goldEarned: null,
        objectives: { dragon: null, baron: 0 },
      },
    ],
  });
  expect(data.teams?.[0].objectives).toEqual({ dragon: null, baron: 0 });
});
it("retains verified ranks and their timestamps if a later poll fails", async () => {
  vi.useFakeTimers();
  const fetchedAt = "2026-09-10T12:00:00Z";
  vi.stubGlobal(
    "fetch",
    vi
      .fn()
      .mockResolvedValueOnce(
        Response.json({
          ...body,
          refreshing: true,
          players: [
            { ...body.players[0], fetchedAt },
            { participantId: 2, status: "loading" },
          ],
        }),
      )
      .mockRejectedValueOnce(new Error("Offline")),
  );
  const { result } = renderHook(() =>
    useCurrentRanks("NA1_test", 420, [1, 2], false),
  );
  await act(() => vi.advanceTimersByTimeAsync(1001));
  expect(result.current.players[0]).toMatchObject({
    status: "ranked",
    fetchedAt,
    stale: true,
    error: "LOOKUP_FAILED",
  });
  expect(result.current.players[1].status).toBe("unavailable");
});

it("shows stale ranks while deferred and resumes polling at the admission deadline", async () => {
  vi.useFakeTimers();
  vi.setSystemTime(new Date("2042-11-01T16:00:00Z"));
  const retryAfterMs = 60000;
  const fetcher = vi.fn()
    .mockResolvedValueOnce(Response.json({ ...body, retryAfterMs, players: [{ ...body.players[0], stale: true }] }))
    .mockResolvedValueOnce(Response.json({ ...body, retryAfterMs: null, refreshing: true }))
    .mockResolvedValueOnce(Response.json(body));
  vi.stubGlobal("fetch", fetcher);
  const { result } = renderHook(() => useCurrentRanks(body.matchId, 420, [1], false));
  await act(() => vi.advanceTimersByTimeAsync(59999));
  expect(result.current.players[0]).toMatchObject({ status: "ranked", stale: true });
  expect(fetcher).toHaveBeenCalledTimes(1);
  await act(() => vi.advanceTimersByTimeAsync(1));
  expect(result.current.refreshing).toBe(true);
  await act(() => vi.advanceTimersByTimeAsync(1000));
  expect(fetcher).toHaveBeenCalledTimes(3);
  expect(result.current.refreshing).toBe(false);
});

it("cancels deferred retries on navigation and unmount", async () => {
  vi.useFakeTimers();
  const retryAfterMs = 60000;
  const fetcher = vi.fn()
    .mockResolvedValueOnce(Response.json({ ...body, retryAfterMs }))
    .mockResolvedValueOnce(Response.json({ ...body, matchId: "NA1_other", retryAfterMs }));
  vi.stubGlobal("fetch", fetcher);
  const { rerender, unmount } = renderHook(
    (id) => useCurrentRanks(id, 420, [1], false), { initialProps: body.matchId },
  );
  await act(() => vi.advanceTimersByTimeAsync(30000));
  rerender("NA1_other");
  await act(() => vi.advanceTimersByTimeAsync(1));
  unmount();
  await act(() => vi.advanceTimersByTimeAsync(60000));
  expect(fetcher).toHaveBeenCalledTimes(2);
});

it.each(["soon", 0, -1, 1.5, 60001])("rejects invalid retry delay %s", (retryAfterMs) => {
  expect(() => parseCurrentRanks({ ...body, retryAfterMs })).toThrow("INVALID_CURRENT_RANKS_RESPONSE");
});

it("polls active players for 30 seconds before waiting for deferred players", async () => {
  vi.useFakeTimers();
  const fetcher = vi.fn(async () => Response.json({
    ...body,
    retryAfterMs: 15000,
    refreshing: true,
    players: [{ ...body.players[0], stale: true }, { participantId: 2, status: "loading" }],
  }));
  vi.stubGlobal("fetch", fetcher);
  const { result } = renderHook(() => useCurrentRanks(body.matchId, 420, [1, 2], false));
  await act(() => vi.advanceTimersByTimeAsync(1000));
  expect(fetcher).toHaveBeenCalledTimes(2);
  await act(() => vi.advanceTimersByTimeAsync(29000));
  expect(fetcher).toHaveBeenCalledTimes(31);
  expect(result.current.players[0]).toMatchObject({ status: "ranked", stale: true });
  await act(() => vi.advanceTimersByTimeAsync(14999));
  expect(fetcher).toHaveBeenCalledTimes(31);
  await act(() => vi.advanceTimersByTimeAsync(1));
  expect(fetcher).toHaveBeenCalledTimes(32);
});

it("backs off repeated short deferrals", async () => {
  vi.useFakeTimers();
  const fetcher = vi.fn(async () => Response.json({ ...body, retryAfterMs: 1 }));
  vi.stubGlobal("fetch", fetcher);
  renderHook(() => useCurrentRanks(body.matchId, 420, [1], false));
  await act(() => vi.advanceTimersByTimeAsync(1));
  expect(fetcher).toHaveBeenCalledTimes(2);
  await act(() => vi.advanceTimersByTimeAsync(60000));
  expect(fetcher.mock.calls.length).toBeLessThan(12);
});

it("shows that a cold roster will retry and keeps cached rank details", () => {
  const ranks = parseCurrentRanks({ ...body, retryAfterMs: 10000, players: [{ participantId: 1, status: "unavailable" }] });
  const summary = render(<AverageRank ranks={ranks} totalPlayers={1} />);
  expect(summary.getByText("Retry scheduled")).toBeVisible();
  const saved = parseCurrentRanks({ ...body, retryAfterMs: 10000, players: [{ ...body.players[0], stale: true }] });
  const details = render(<RankDetails ranks={saved} totalPlayers={1} queueId={420} />);
  expect(details.getByText(/Some ranks are stale/)).toBeInTheDocument();
});

it("gives newly admitted players a fresh polling window while other players are refreshing", async () => {
  vi.useFakeTimers();
  const start = Date.now();
  const fetcher = vi.fn(async () => {
    const elapsed = Date.now() - start;
    if (elapsed >= 32000) return Response.json(body);
    return Response.json({
      ...body,
      refreshing: true,
      retryAfterMs: elapsed < 29000 ? 29000 - elapsed : null,
      players: [{ participantId: 1, status: "loading" }, { participantId: 2, status: "unavailable" }],
    });
  });
  vi.stubGlobal("fetch", fetcher);
  const { result } = renderHook(() => useCurrentRanks(body.matchId, 420, [1, 2], false));
  await act(() => vi.advanceTimersByTimeAsync(29000));
  expect(result.current.refreshing).toBe(true);
  await act(() => vi.advanceTimersByTimeAsync(3000));
  expect(result.current.players[0].status).toBe("ranked");
  expect(result.current.refreshing).toBe(false);
});
