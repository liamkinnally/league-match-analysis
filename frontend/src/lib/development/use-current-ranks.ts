"use client";

import { useEffect, useState } from "react";
import { parseCurrentRanks } from "./response-guards";
import { queueType } from "./results";
import type { CurrentRanks, PlayerRank } from "./types";

export function useCurrentRanks(
  matchId: string,
  queueId: number,
  participantIds: number[],
  invented: boolean,
) {
  const rosterKey = participantIds.join(",");
  const type = queueType(queueId);
  const [state, setState] = useState<CurrentRanks | null>(null);
  useEffect(() => {
    if (!type || invented) return;
    const ids = rosterKey.split(",").map(Number);
    const controller = new AbortController();
    let timer: ReturnType<typeof setTimeout>;
    let deadline: number | null = null;
    let waitingForAdmission = false;
    let shortRetryFloor = 0;
    const poll = async () => {
      try {
        const response = await fetch(
          `/api/matches/${encodeURIComponent(matchId)}/ranks`,
          {
            cache: "no-store",
            signal: AbortSignal.any([
              controller.signal,
              AbortSignal.timeout(8000),
            ]),
          },
        );
        if (!response.ok) throw new Error("RANKS_UNAVAILABLE");
        const next = parseCurrentRanks(await response.json());
        if (next.matchId !== matchId || next.queueType !== type)
          throw new Error("MISMATCHED_RANK_QUEUE");
        next.players = ids.map(
          (id) =>
            next.players.find((p) => p.participantId === id) ?? {
              participantId: id,
              status: "unavailable",
            },
        );
        if (controller.signal.aborted) return;
        if (next.retryAfterMs == null && waitingForAdmission) {
          deadline = null;
          shortRetryFloor = 0;
        }
        waitingForAdmission = next.retryAfterMs != null;
        if (!next.refreshing) deadline = null;
        else deadline ??= performance.now() + 30000;
        const timedOut = deadline !== null && performance.now() >= deadline;
        if (timedOut) {
          next.refreshing = false;
          next.players = next.players.map((p) =>
            p.status === "loading"
              ? { ...p, status: "unavailable", error: "LOOKUP_TIMEOUT" }
              : p,
          );
        }
        setState(next);
        if (next.refreshing) {
          timer = setTimeout(poll, 1000);
        } else if (next.retryAfterMs != null) {
          let delay = next.retryAfterMs;
          if (delay <= 1000) {
            delay = Math.max(delay, shortRetryFloor);
            shortRetryFloor = Math.min(60000, Math.max(1000, delay * 2));
          } else {
            shortRetryFloor = 0;
          }
          timer = setTimeout(poll, delay);
        }
      } catch {
        if (!controller.signal.aborted)
          setState((previous) => ({
            matchId,
            queueType: type,
            refreshing: false,
            players: ids.map((participantId) => {
              const verified =
                previous?.matchId === matchId && previous.queueType === type
                  ? previous.players.find(
                      (p) => p.participantId === participantId,
                    )
                  : undefined;
              return verified &&
                (verified.status === "ranked" || verified.status === "unranked")
                ? { ...verified, stale: true, error: "LOOKUP_FAILED" }
                : {
                    participantId,
                    status: "unavailable",
                    error: "LOOKUP_FAILED",
                  };
            }),
          }));
      }
    };
    void poll();
    return () => {
      controller.abort();
      clearTimeout(timer);
    };
  }, [matchId, type, rosterKey, invented]);
  const initial: PlayerRank[] = participantIds.map((participantId) => ({
    participantId,
    status: type && !invented ? "loading" : "unavailable",
  }));
  return state?.matchId === matchId && state.queueType === type && !invented
    ? state
    : {
        matchId,
        queueType: type,
        refreshing: Boolean(type && !invented),
        players: initial,
      };
}
