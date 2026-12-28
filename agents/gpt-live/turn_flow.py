"""Private, revision-aware game time. No background tasks or spoken countdown."""
from dataclasses import dataclass


def seconds_left(state, now_ms):
    deadline = int(state.get("deadlineMs") or 0)
    if not deadline or state.get("phase") != "active" or state.get("isPaused"):
        return None
    return max(0, (deadline - now_ms + 999) // 1000)


@dataclass
class TurnPace:
    remaining: int | None = None
    last_note: tuple | None = None

    def observe(self, state, now_ms):
        self.remaining = n = seconds_left(state, now_ms)
        if not n or state.get("role") not in ("guesser", "explainer"):
            self.last_note = None
            return None
        # Recompute every poll. Prompt only for a new card or pace boundary,
        # including after late join, missed polls and a resumed deadline.
        bucket = (n + 9) // 10 if n > 10 else 1 if n > 5 else 0 if n > 2 else -1
        key = (state.get("turnId"), state["role"], state.get("cardRevision"), bucket)
        if key == self.last_note:
            return None
        self.last_note = key
        return (f"Молча учти таймер: осталось {n} с." +
                (" Только самое короткое и точное." if n <= 10 else ""))
