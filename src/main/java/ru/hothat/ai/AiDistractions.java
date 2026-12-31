package ru.hothat.ai;

import ru.hothat.game.api.CampTimeline;
import ru.hothat.game.domain.MatchPhase;
import ru.hothat.game.domain.MatchState;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/** Only what the active pair could see. No recording requests, hidden cards, media URLs or authors. */
final class AiDistractions {
    private AiDistractions() {}

    record Cue(String id, String type, String targetUid, long at, long until, String label) {}

    private static final Set<String> SHOTS = Set.of("tomato","egg","banana");
    private static final Set<String> VISIBLE = Set.of(
            "crocodile","voice_apozh","voice_bogdan","voice_potsyk","voice_shirik","voice_vini",
            "voice_vitya","voice_toretto","voice_dasha","voice_ghost","mask_kit_zhirik",
            "mask_kit3_bear","mask_kit3_dog","mask_kit3_raccoon","mask_kit3_cat",
            "meme","object","poop","fart","mega_text");
    private static final Set<String> CAMP = Set.of("dance","banner","write","wash","clean");

    static List<Cue> current(MatchState g, CampTimeline camp, long now) {
        if (!g.isSabotageMode() || g.getPhase()!=MatchPhase.ACTIVE || g.isPaused()
                || g.getTurnId()==null || g.getExplainerUid()==null || g.getGuesserUid()==null)
            return List.of();
        long start = g.getTurnStartedAtMs()==null ? 0 : g.getTurnStartedAtMs();
        List<Cue> cues = new ArrayList<>();
        for (var e : g.getRecentEvents()) {
            if (e.gameNumber()!=g.getGameNumber() || e.createdAtMs()<start || e.createdAtMs()>now
                    || e.id()==null || e.type()==null || !inPair(g,e.targetUid())) continue;
            boolean shot = SHOTS.contains(e.type());
            if (!shot && !VISIBLE.contains(e.type())) continue;
            // Browser TOMATO_FLIGHT_MS, TOMATO_MUTE_MS also apply to eggs and bananas.
            long at = e.createdAtMs() + (shot ? 1250 : 0);
            long until = at + (shot ? 2000 : "fart".equals(e.type()) ? 1800 : e.durationMs());
            if (until<=now) continue;
            String title = "meme".equals(e.type()) ? label(e.memeTitle(),72) : "";
            cues.add(new Cue(e.id(),e.type(),e.targetUid(),at,until,title));
        }
        if (camp!=null) for (var c : camp.current(g,now)) {
            if (c.game()!=g.getGameNumber() || !Objects.equals(c.turn(),g.getTurnId())
                    || !CAMP.contains(c.type()) || !inPair(g,c.targetUid()) || c.expires()<=now) continue;
            String ink = "write".equals(c.type()) ? label(c.text(),24) : "";
            // Approach first, then approximate the lettering time from camp-prank-text.js.
            long at = c.at() + 4500;
            if (!ink.isEmpty()) at += Math.max(2200,1000 + 700L*ink.replace(" ","").length());
            if (at<=now) cues.add(new Cue(c.id(),c.type(),c.targetUid(),at,c.expires(),ink));
        }
        return cues;
    }

    private static boolean inPair(MatchState g,String uid) {
        return uid==null || uid.equals(g.getExplainerUid()) || uid.equals(g.getGuesserUid());
    }

    private static String label(String s,int limit) {
        if (s==null || s.contains("://")) return "";
        StringBuilder result = new StringBuilder();
        s.codePoints().filter(cp -> !Character.isISOControl(cp) && Character.getType(cp)!=Character.FORMAT)
                .limit(limit).forEach(result::appendCodePoint);
        return result.toString().strip();
    }
}
