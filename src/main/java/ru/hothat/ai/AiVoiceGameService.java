package ru.hothat.ai;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.hothat.config.ApiException;
import ru.hothat.game.domain.MatchEngine;
import ru.hothat.game.domain.MatchPhase;
import ru.hothat.game.domain.MatchState;
import ru.hothat.game.domain.TurnStarted;
import ru.hothat.game.domain.WordResolved;
import ru.hothat.game.domain.TurnRules;
import ru.hothat.game.store.MatchSession;
import ru.hothat.game.store.MatchStore;
import ru.hothat.repository.GetterRoom;

import java.util.*;
import java.util.regex.Pattern;

/**
 * Server-authoritative game tools ONLY for a currently dispatched AI seat.
 * No arbitrary model-provided word, score, countdown, team or role is trusted.
 */
@Service @RequiredArgsConstructor
public class AiVoiceGameService {
    private final MatchStore matches;
    private final AiVoiceUsageService usage;
    private final MatchEngine engine;
    private final GetterRoom rooms;
    private final AiVoiceWordMemoryService wordMemory;

    // Older workers omit both fields while rolling out. Otherwise validate the
    // original audio card, even when two consecutive cards have identical text.
    private static boolean sameCard(MatchState state,String turn,Integer revision) {
        if (turn==null && revision==null) return true;
        return turn!=null && revision!=null && turn.equals(state.getTurnId())
                && revision==state.getGuessedWords().size();
    }

    private record Verified(AiVoiceSession usage,MatchState game,String humanUid) {}
    private Verified verify(String sessionId) {
        AiVoiceSession u=usage.byId(sessionId)
                .orElseThrow(()->ApiException.of("AI_SESSION_NOT_FOUND",404));
        if (!List.of("running","pending").contains(u.getStatus()))
            throw ApiException.of("AI_VOICE_SESSION_INACTIVE",409);
        MatchState state=matches.read(u.getRoomId());
        if(AwardVoices.award(u)){
            if(!AwardVoices.live(u,System.currentTimeMillis())||state.getPhase()!=MatchPhase.FINISHED
                    ||state.getGameNumber()!=u.getGameNumber()||state.isRanked()
                    ||!state.rosterOf(u.getTeamId()).contains(u.getBotUid()))
                throw ApiException.of("AI_AWARDS_ENDED",409);
            return new Verified(u,state,u.getSpeakerUid());
        }
        if ("smalltalk".equals(u.getMode())) {
            if(AiVoiceUsageService.social(u) && (state.getPhase()==MatchPhase.FINISHED ||
                    Objects.equals(state.getCurrentTeamId(),u.getTeamId()) ||
                    !state.rosterOf(u.getTeamId()).containsAll(List.of(u.getBotUid(),u.getSpeakerUid()))))
                throw ApiException.of("AI_PARTNER_ONLY",403);
            if(u.getSpeakerUid()==null || u.getSpeakerUid().isBlank() ||
                    rooms.getPlayer(u.getRoomId(),u.getSpeakerUid()).isEmpty() ||
                    rooms.getPlayer(u.getRoomId(),u.getBotUid()).isEmpty() ||
                    !Objects.equals(state.getGameNumber(),u.getGameNumber()))
                throw ApiException.of("AI_SMALLTALK_NOT_IN_ROOM",403);
            return new Verified(u,state,u.getSpeakerUid());
        }
        if (state.isRanked() || state.getGameNumber()!=u.getGameNumber()
                || !Objects.equals(state.getCurrentTeamId(),u.getTeamId())
                || !List.of(MatchPhase.TURN_INTRO,MatchPhase.ACTIVE).contains(state.getPhase()))
            throw ApiException.of("AI_NOT_ACTIVE_TEAM",409);
        List<String> roster=state.rosterOf(u.getTeamId());
        if (roster.size()!=2 || !roster.contains(u.getBotUid()))
            throw ApiException.of("AI_NOT_IN_GAME_ROSTER",403);
        String other=roster.stream().filter(id->!id.equals(u.getBotUid())).findFirst().orElse("");
        // The stored match roster may temporarily lag behind actual team
        // memberships. A stale AI team must never claim an unrelated teammate
        // or change the bot's character/voice during another team's turn.
        for(String seatUid:roster){
            ru.hothat.model.room.RoomPlayer seat=rooms.getPlayer(u.getRoomId(),seatUid)
                    .orElseThrow(()->ApiException.of("AI_ACTUAL_SEAT_MISSING",409));
            if(!Objects.equals(seat.getTeamId(),u.getTeamId()))
                throw ApiException.of("AI_ACTUAL_TEAM_MISMATCH",409);
        }
        if (other.startsWith("testbot-")) {
            // Scripted partners exist only in admin test rooms. They never
            // supply a microphone track; the runner acts on their behalf.
            // Check the authoritative room test-bot list AND the saved seat.
            ru.hothat.model.room.Room room=rooms.getById(u.getRoomId())
                    .orElseThrow(()->ApiException.of("AI_TEST_ROOM_REQUIRED",403));
            ru.hothat.model.room.RoomPlayer teammate=rooms.getPlayer(u.getRoomId(),other)
                    .orElseThrow(()->ApiException.of("AI_SCRIPTED_PARTNER_MISSING",403));
            if(!Boolean.TRUE.equals(room.getIsTestRoom())
                    || room.getTestBotIds()==null || !room.getTestBotIds().contains(other)
                    || !Boolean.TRUE.equals(teammate.getIsTestBot())
                    || AiVoiceSeatPolicy.isAi(teammate.getUid()))
                throw ApiException.of("AI_NEEDS_HUMAN_PARTNER",403);
        }
        if(AiVoiceSeatPolicy.isAi(other)){
            // Only an actual two-AI roster, already validated when OWNER placed
            // the seats, is allowed. Human voices from other teams cannot score.
            if(rooms.getPlayer(u.getRoomId(),other).isEmpty()
                    || rooms.getPlayer(u.getRoomId(),u.getBotUid()).isEmpty())
                throw ApiException.of("AI_DUO_ROSTER_INVALID",403);
        }
        return new Verified(u,state,other);
    }

    private static ru.hothat.game.domain.SabotageEvent activeVoice(MatchState g,String bot,long now){
        if(g.getPhase()!=MatchPhase.ACTIVE||g.isPaused()||!Objects.equals(g.getExplainerUid(),bot)||
                g.getLocks().voiceUntil()<=now)return null;
        return java.util.stream.Stream.concat(java.util.stream.Stream.ofNullable(g.getLastEvent()),
                g.getRecentEvents().stream()).filter(Objects::nonNull)
            .filter(e->Objects.equals(e.targetUid(),bot)&&e.gameNumber()==g.getGameNumber()&&
                ru.hothat.testbot.api.VoiceModelGateway.profileForWeapon(e.type())!=null&&
                e.createdAtMs()<=now&&now-e.createdAtMs()<Math.min(30000,e.durationMs())&&
                (g.getTurnStartedAtMs()==null||e.createdAtMs()>=g.getTurnStartedAtMs()))
            .max(Comparator.comparingLong(e->e.createdAtMs())).orElse(null);
    }

    @Transactional(readOnly=true)
    public String voiceForSession(String sessionId,String eventId){
        var v=verify(sessionId);
        var shot=activeVoice(v.game(),v.usage().getBotUid(),System.currentTimeMillis());
        if(shot==null||!shot.id().equals(eventId)||"smalltalk".equals(v.usage().getMode()))
            throw ApiException.of("RVC_GAME_EFFECT_REQUIRED",403);
        return shot.type().substring(6);
    }

    @Transactional(readOnly=true)
    public Map<String,Object> context(String sessionId) {
        Verified valid=verify(sessionId);
        MatchState g=valid.game();
        AiVoiceSession u=valid.usage();
        boolean smalltalk="smalltalk".equals(u.getMode());
        boolean aiExplaining=!smalltalk && g.getPhase()==MatchPhase.ACTIVE
                && Objects.equals(g.getExplainerUid(),u.getBotUid());
        boolean aiGuessing=!smalltalk && g.getPhase()==MatchPhase.ACTIVE
                && Objects.equals(g.getGuesserUid(),u.getBotUid());
        Map<String,Object> view=new LinkedHashMap<>();
        view.put("roomId",u.getRoomId());
        view.put("gameNumber",g.getGameNumber());
        view.put("phase",g.getPhase().name().toLowerCase(java.util.Locale.ROOT));
        view.put("botUid",u.getBotUid());
        AiVoiceCharacters.Character character=AiVoiceCharacters.byName(
                rooms.getPlayer(u.getRoomId(),u.getBotUid())
                        .map(ru.hothat.model.room.RoomPlayer::getName).orElse("Рублиша"));
        view.put("characterId",character.id());
        view.put("characterName",character.name());
        view.put("voice",character.voice());
        view.put("personality",character.personality());
        if("zhirik".equals(character.id())){
            var preparation=ZhirikPreparation.get(u.getRoomId(),u.getBotUid());
            view.put("preparedStyle",preparation.ready()?preparation.notes():"");
            view.put("prepareOnly",smalltalk && u.getTurnKey()!=null && u.getTurnKey().startsWith("smalltalk:prepare:"));
        }
        view.put("humanUid",valid.humanUid()); // legacy key: linked teammate identity
        boolean duo=AiVoiceSeatPolicy.isAi(valid.humanUid());
        view.put("aiDuo",duo);
        view.put("scriptedPartner",!smalltalk && valid.humanUid().startsWith("testbot-"));
        view.put("designatedExplainerUid",duo && !g.rosterOf(u.getTeamId()).isEmpty()
                ? g.rosterOf(u.getTeamId()).get(0) : "");
        view.put("isPaused",g.isPaused());
        view.put("mode",smalltalk?"smalltalk":"game");
        view.put("role",smalltalk?"smalltalk":aiExplaining?"explainer":aiGuessing?"guesser":"unselected");
        view.put("turnId",g.getTurnId());
        view.put("deadlineMs",g.getPhase()==MatchPhase.ACTIVE?TurnRules.deadline(g):0);
        view.put("currentWord",aiExplaining?g.getCurrentWord():null);
        // Only authorize speech captions while the current explaining agent
        // is actually under a server-recorded Crocodile event.
        long now=System.currentTimeMillis();
        if(aiExplaining&&!g.isPaused()){
            var shot=activeVoice(g,u.getBotUid(),now);
            if(shot!=null){
                view.put("voiceEvent",shot.id());
                view.put("voiceProfile",shot.type().substring(6));
                view.put("voiceUntilMs",shot.createdAtMs()+Math.min(30000,shot.durationMs()));
            }
        }
        if(aiExplaining&&!g.isPaused()){
            long reverse=g.getRecentEvents().stream()
                    .filter(e->"voice_apozh".equals(e.type()) && Objects.equals(e.targetUid(),u.getBotUid())
                        && e.gameNumber()==g.getGameNumber() && e.createdAtMs()<=now
                        && (g.getTurnStartedAtMs()==null||e.createdAtMs()>=g.getTurnStartedAtMs()))
                    .mapToLong(e->e.createdAtMs()+e.durationMs()).max().orElse(0);
            if(reverse>now)view.put("reverseUntilMs",reverse);
        }
        long crocodileUntil=aiExplaining && !g.isPaused()
                ? g.getRecentEvents().stream()
                    .filter(e->"crocodile".equals(e.type()) && Objects.equals(e.targetUid(),u.getBotUid())
                            && e.gameNumber()==g.getGameNumber())
                    .mapToLong(e->e.createdAtMs()+e.durationMs()).max().orElse(0L)
                : 0L;
        view.put("crocodileUntilMs",crocodileUntil>now?crocodileUntil:0L);
        // The former first-turn owner QA exception is disabled. Keep this
        // compatibility field false so even older agents never mute the peer
        // merely because the timer reached fifteen seconds.
        view.put("testOwnerCrocodileMute",false);
        // Per-turn monotonic revision of the actual card. Unlike spelling,
        // this changes even if the bag contains a repeated word.
        view.put("cardRevision",g.getGuessedWords().size());
        // Read the ordered verdicts and the revision from the SAME match
        // snapshot. A human may click several times between two worker polls.
        // No secret, bag, or client-supplied text in the public verdicts.
        if(aiGuessing || aiExplaining) {
            view.put("cardResults",g.getGuessedWords().stream()
                    .map(card -> card.skipped() ? "skipped" : "guessed").toList());
            view.put("turnScore",g.getCurrentTurnScore());
            view.put("lastActionAtMs",g.getLastActionAtMs());
        }
        view.put("wordsLeft",g.getWordsLeft());
        if(AiVoiceUsageService.social(u)){
            view.put("mode","table");
            view.put("awardCast",List.of(Map.of("uid",u.getBotUid(),"name",g.nameOf(u.getBotUid()))));
            view.put("humanSeats",rooms.getPlayers(u.getRoomId()).stream().filter(AiVoiceSeatPolicy::isHuman)
                    .map(ru.hothat.model.room.RoomPlayer::getUid).toList());
            view.put("awardUntil",u.getCreatedAt().toEpochMilli()+180000L);
            view.put("discussion","Фаза "+g.getPhase()+", играет "+g.getCurrentTeamId()+
                    ", объясняет "+(g.getExplainerUid()==null?"—":g.nameOf(g.getExplainerUid()))+
                    ", последняя угаданная бумажка "+g.getLastGuessedWord()+", осталось секунд "+
                    (g.getPhase()==MatchPhase.ACTIVE?Math.max(0,(TurnRules.deadline(g)-now)/1000):0));
        }
        if(!smalltalk || AwardVoices.award(u) || AiVoiceUsageService.social(u))
            view.put("standings",AwardVoices.scoreboard(g,rooms.getTeams(u.getRoomId())));
        if(AwardVoices.award(u)){
            var room=rooms.getById(u.getRoomId()).orElseThrow(()->ApiException.of("ROOM_NOT_FOUND",404));
            var allSeats=usage.awards(u.getRoomId(),g.getGameNumber());
            view.put("awardSeatCount",allSeats.size());
            var active=allSeats.stream().filter(s->AwardVoices.live(s,now))
                .map(s->Map.of("uid",s.getBotUid(),"name",g.nameOf(s.getBotUid()))).toList();
            var present=rooms.getPlayers(u.getRoomId()).stream().filter(AiVoiceSeatPolicy::isHuman)
                    .map(ru.hothat.model.room.RoomPlayer::getUid).toList();
            var heard=g.allPlayers().stream().filter(present::contains).toList();
            view.put("awardCast",active);
            view.put("humanSeats",heard);
            view.put("awardUntil",AwardVoices.until(u));
            view.put("clipOffered",room.allowsHighlights(g.getGameNumber()));
            view.put("mode","awards");
            view.put("role","awards");
        }
        if(smalltalk&&g.getPhase()==MatchPhase.FINISHED){
            var teams=rooms.getTeams(u.getRoomId());
            teams.stream().filter(t->Objects.equals(t.getTeamId(),u.getTeamId()) ||
                (t.getMemberUids()!=null&&t.getMemberUids().contains(u.getBotUid()))).findFirst().ifPresent(t->{
                int score=Objects.requireNonNullElse(t.getScore(),0);
                view.put("placement",1+teams.stream().filter(other->Objects.requireNonNullElse(other.getScore(),0)>score).count());
                view.put("tied",teams.stream().filter(other->Objects.requireNonNullElse(other.getScore(),0)==score).count()>1);
                view.put("finalScore",score);
                view.put("totalTeams",teams.size());
            });
        }
        view.put("teamActive",!smalltalk);
        // Only previously resolved (never upcoming/secret) words from this AI team.
        view.put("recentWords",wordMemory.recent(u.getRoomId(),g.getGameNumber(),u.getTeamId()));
        return view;
    }

    public Map<String,Object> preparation(String sessionId,int percent,String stage,String notes){
        Verified v=verify(sessionId);
        AiVoiceSession u=v.usage();
        if(!"smalltalk".equals(u.getMode())||u.getTurnKey()==null||!u.getTurnKey().startsWith("smalltalk:prepare:"))
            throw ApiException.of("AI_PREPARATION_ONLY",403);
        if(!Set.of("warming","connecting","listening","analyzing","ready","failed").contains(stage)
                ||percent<5||percent>100||notes!=null&&notes.length()>600)
            throw ApiException.of("AI_PREPARATION_INVALID",400);
        boolean ok=ZhirikPreparation.update(u.getRoomId(),u.getBotUid(),sessionId,percent,stage,notes);
        return Map.of("accepted",ok);
    }

    @Transactional
    public Map<String,Object> aiChoosesToExplain(String sessionId) {
        Verified valid=verify(sessionId);
        if("smalltalk".equals(valid.usage().getMode()))
            throw ApiException.of("AI_SMALLTALK_GAME_ACTION_FORBIDDEN",403);
        if (valid.game().isPaused())throw ApiException.of("AI_GAME_PAUSED",409);
        MatchSession session=matches.open(valid.usage().getRoomId());
        MatchState game=session.state();
        if(game.isRanked() || !Objects.equals(game.getCurrentTeamId(),valid.usage().getTeamId()))
            throw ApiException.of("AI_NOT_ACTIVE_TEAM",409);
        if(AiVoiceSeatPolicy.isAi(valid.humanUid())){
            List<String> duoRoster=game.rosterOf(valid.usage().getTeamId());
            // The server, not either LLM, chooses a single speaker.
            // Without this, guesser could also invoke choose_to_explain,
            // creating two competing LiveKit turn roles.
            if(duoRoster.isEmpty() || !Objects.equals(
                    duoRoster.get(0),valid.usage().getBotUid()))
                throw ApiException.of("AI_DUO_GUESSER_CANNOT_EXPLAIN",403);
        }
        TurnStarted started=engine.beginTurn(game,valid.usage().getBotUid());
        session.commit();
        return Map.of("ok",true,"outcome",started.outcome().name(),"role","explainer");
    }

    /** ASR may add an introductory particle, punctuation or omit the dots on ё.
     * Keep the entire answer in order, including every inflection. */
    @Transactional
    public Map<String,Object> nextPaper(String roomId,String uid,String bot,String turn,long seen){
        MatchSession txn=matches.open(roomId);
        MatchState g=txn.state();
        String team=g.getCurrentTeamId();
        if(g.getPhase()!=MatchPhase.ACTIVE||g.isPaused()||!Objects.equals(g.getTurnId(),turn)
                ||g.getLastActionAtMs()!=seen)throw ApiException.of("WORD_ADVANCED",409);
        if(!AiVoiceSeatPolicy.isAi(bot)||!bot.equals(g.getExplainerUid())||!uid.equals(g.getGuesserUid())
                ||!g.rosterOf(team).containsAll(List.of(uid,bot))
                ||rooms.getPlayer(roomId,uid).filter(AiVoiceSeatPolicy::isHuman).filter(p->Objects.equals(team,p.getTeamId())).isEmpty()
                ||rooms.getPlayer(roomId,bot).filter(p->Objects.equals(team,p.getTeamId())).isEmpty())
            throw ApiException.of("AI_PARTNER_ONLY",403);
        String id="next_"+java.util.UUID.randomUUID();
        WordResolved result=engine.skip(g,turn,id);
        txn.commit();
        wordMemory.record(roomId,g.getGameNumber(),team,turn,id,result.word(),"skipped",
                result.outcome()==WordResolved.Outcome.SKIPPED);
        return Map.of("skipped",result.outcome()==WordResolved.Outcome.SKIPPED,"lastActionAtMs",g.getLastActionAtMs());
    }

    public static boolean exactWordSpoken(String target,String transcript) {
        String expected=wordsOnly(target),heard=wordsOnly(transcript);
        if(expected.isBlank()||heard.isBlank())return false;
        if(expected.equals(heard))return true;
        for(String prefix:List.of("это ","а это ","ну ","ну это ","наверное ","может ","может это "))
            if(heard.equals(prefix+expected))return true;
        return false;
    }

    private static String wordsOnly(String text) {
        if(text==null)return "";
        return text.toLowerCase(Locale.ROOT).replace('ё','е')
                .replaceAll("[^\\p{L}\\p{Nd}]+"," ").trim()
                .replaceAll(" +"," ");
    }

    /**
     * Transcript comes from the INPUT transcription stream, not from the LLM.
     * The speaker identity must be the one genuine human teammate.
     */
    @Transactional
    public Map<String,Object> observedSpeech(String sessionId,String speakerUid,
                                             String transcript,String wordActionId) {
        return observedSpeech(sessionId,speakerUid,transcript,wordActionId,null,null);
    }

    @Transactional
    public Map<String,Object> observedSpeech(String sessionId,String speakerUid,
                                             String transcript,String wordActionId,
            String expectedTurn,Integer expectedCard) {
        Verified valid=verify(sessionId);
        if("smalltalk".equals(valid.usage().getMode()))
            throw ApiException.of("AI_SMALLTALK_GAME_ACTION_FORBIDDEN",403);
        if (!valid.humanUid().equals(speakerUid))return Map.of("matched",false,"reason","OTHER_SPEAKER");
        MatchState snapshot=valid.game();
        if(snapshot.getPhase()!=MatchPhase.ACTIVE ||
                !valid.usage().getBotUid().equals(snapshot.getExplainerUid()))
            return Map.of("matched",false,"reason","AI_NOT_EXPLAINING");
        if (!sameCard(snapshot,expectedTurn,expectedCard))
            return Map.of("matched",false,"reason","WORD_ADVANCED");
        if (!exactWordSpoken(snapshot.getCurrentWord(),transcript))
            return Map.of("matched",false,"reason","FORM_NOT_EXACT");
        if (!wordActionId.matches("^[A-Za-z0-9_-]{6,80}$"))
            throw ApiException.of("AI_WORD_ACTION_ID_INVALID",400);
        MatchSession txn=matches.open(valid.usage().getRoomId());
        MatchState game=txn.state();
        if (!Objects.equals(snapshot.getTurnId(),game.getTurnId()) ||
                snapshot.getGuessedWords().size()!=game.getGuessedWords().size() ||
                !Objects.equals(snapshot.getCurrentWord(),game.getCurrentWord()) ||
                game.isPaused())throw ApiException.of("AI_STALE_WORD",409);
        String teamId=game.getCurrentTeamId();
        WordResolved resolved=engine.guess(game,game.getTurnId(),wordActionId);
        // An utterance may reach this transaction after the final-word grace
        // period. TURN_EXPIRED is NOT a correct counted guess, even if the
        // speech happens to contain the right word. Never say "Верно!" for 0.
        if (resolved.outcome()!=WordResolved.Outcome.COUNTED) {
            if (resolved.outcome()==WordResolved.Outcome.TURN_EXPIRED)txn.commit();
            return Map.of("matched",false,"reason","NOT_COUNTED",
                    "turnClosed",resolved.turnClosed());
        }
        txn.addTeamScore(teamId,resolved.teamScoreDelta());
        txn.commit();
        wordMemory.record(valid.usage().getRoomId(),game.getGameNumber(),teamId,
                game.getTurnId(),wordActionId,resolved.word(),"guessed",true);
        return Map.of("matched",true,"action","guessed","word",resolved.word()==null?"":resolved.word(),
                "turnClosed",resolved.turnClosed());
    }

    /**
     * A human's teammate is allowed to adjudicate the game, just like a
     * human explainer pressing "Угадали". A short verbal "Да!" is NOT a
     * score by itself: the trusted worker must submit the actual finalized
     * HUMAN utterance, a one-shot explicit AI approval, and the EXACT turn
     * and card revision the explainer was judging.
     *
     * Verbal approval is subject to exactly the same ASR rules.
     * It never scores from the assistant's own secret or a stale card.
     */
    @Transactional
    public Map<String,Object> assistantApprovesHumanGuess(
            String sessionId,String speakerUid,String transcript,
            String approvalText,String expectedTurnId,int expectedRevision,
            String wordActionId) {
        Verified valid=verify(sessionId);
        AiVoiceSession u=valid.usage();
        if("smalltalk".equals(u.getMode()) ||
                AiVoiceSeatPolicy.isAi(valid.humanUid()))
            return Map.of("matched",false,"reason","HUMAN_AI_GAME_ONLY");
        if(!Objects.equals(valid.humanUid(),speakerUid))
            return Map.of("matched",false,"reason","OTHER_SPEAKER");
        if(transcript==null || transcript.isBlank() || transcript.length()>500 ||
                !explicitVoiceApproval(approvalText))
            return Map.of("matched",false,"reason","APPROVAL_NOT_EXPLICIT");
        if(wordActionId==null ||
                !wordActionId.matches("^[A-Za-z0-9_-]{6,80}$"))
            throw ApiException.of("AI_WORD_ACTION_ID_INVALID",400);
        MatchSession txn=matches.open(u.getRoomId());
        MatchState game=txn.state();
        if(game.getPhase()!=MatchPhase.ACTIVE || game.isPaused() ||
                !Objects.equals(game.getTurnId(),expectedTurnId) ||
                game.getGuessedWords().size()!=expectedRevision ||
                !Objects.equals(game.getExplainerUid(),u.getBotUid()) ||
                !Objects.equals(game.getGuesserUid(),speakerUid))
            return Map.of("matched",false,"reason","WORD_ADVANCED");
        if(!exactWordSpoken(game.getCurrentWord(),transcript))
            return Map.of("matched",false,"reason",wordsOnly(game.getCurrentWord()).contains(" ")
                ?"COMPOUND_NOT_COMPLETE":"FORM_NOT_EXACT");
        String teamId=game.getCurrentTeamId();
        WordResolved resolved=engine.guess(game,game.getTurnId(),wordActionId);
        if(resolved.outcome()!=WordResolved.Outcome.COUNTED) {
            if(resolved.outcome()==WordResolved.Outcome.TURN_EXPIRED)txn.commit();
            return Map.of("matched",false,"reason","NOT_COUNTED",
                    "turnClosed",resolved.turnClosed());
        }
        txn.addTeamScore(teamId,resolved.teamScoreDelta());
        txn.commit();
        wordMemory.record(u.getRoomId(),game.getGameNumber(),teamId,
                game.getTurnId(),wordActionId,resolved.word(),"guessed",true);
        return Map.of("matched",true,"action","guessed",
                "turnClosed",resolved.turnClosed());
    }

    static boolean explicitVoiceApproval(String text) {
        if(text==null)return false;
        String normalized=wordsOnly(text);
        // Deliberately reject "да, но какой?" and other PARTIAL approvals.
        // Only unequivocal short standalone approvals may click a word.
        return Set.of("да","верно","точно","правильно","есть",
                "угадал","угадала","именно","это оно","так и есть")
                .contains(normalized);
    }

    /**
     * An authenticated AI's OWN completed spoken answer is authoritative
     * evidence ONLY for a verified two-AI team; in a human+AI team,
     * the explaining HUMAN presses "Угадали" manually.
     * The AI explainer's secret word can never score itself.
     *
     * A model claiming "correct" is never evidence: require an exact match
     * to the current server secret word and the current live turn.
     */
    @Transactional
    public Map<String,Object> guessedByDuetVoice(String sessionId,
                                                 String transcript,String actionId) {
        return guessedByDuetVoice(sessionId,transcript,actionId,null,null);
    }

    @Transactional
    public Map<String,Object> guessedByDuetVoice(String sessionId,
                                                 String transcript,String actionId,
            String expectedTurn,Integer expectedCard) {
        Verified valid=verify(sessionId);
        MatchState snapshot=valid.game();
        AiVoiceSession u=valid.usage();
        if ("smalltalk".equals(u.getMode()))
            return Map.of("matched",false,"reason","AI_GAME_ONLY");
        // A human explainer alone decides when an AI teammate has guessed.
        // Automatic speech-to-score is reserved for genuine AI+AI pairs.
        if (!AiVoiceSeatPolicy.isAi(valid.humanUid()))
            return Map.of("matched",false,"reason","HUMAN_EXPLAINER_MUST_CONFIRM");
        if (snapshot.getPhase()!=MatchPhase.ACTIVE
                || snapshot.isPaused()
                || !Objects.equals(snapshot.getGuesserUid(),u.getBotUid())
                || !Objects.equals(snapshot.getExplainerUid(),valid.humanUid()))
            return Map.of("matched",false,"reason","AI_GUESSER_ONLY");
        if (!sameCard(snapshot,expectedTurn,expectedCard))
            return Map.of("matched",false,"reason","WORD_ADVANCED");
        if (!exactWordSpoken(snapshot.getCurrentWord(),transcript))
            return Map.of("matched",false,"reason","FORM_NOT_EXACT");
        if (actionId==null || !actionId.matches("^[A-Za-z0-9_-]{6,80}$"))
            throw ApiException.of("AI_WORD_ACTION_ID_INVALID",400);
        MatchSession txn=matches.open(u.getRoomId());
        MatchState game=txn.state();
        if (!Objects.equals(snapshot.getTurnId(),game.getTurnId())
                || snapshot.getGuessedWords().size()!=game.getGuessedWords().size()
                || !Objects.equals(snapshot.getCurrentWord(),game.getCurrentWord())
                || game.isPaused() || game.getPhase()!=MatchPhase.ACTIVE)
            return Map.of("matched",false,"reason","WORD_ADVANCED");
        String teamId=game.getCurrentTeamId();
        WordResolved resolved=engine.guess(game,game.getTurnId(),actionId);
        if (resolved.outcome()!=WordResolved.Outcome.COUNTED) {
            if (resolved.outcome()==WordResolved.Outcome.TURN_EXPIRED)txn.commit();
            return Map.of("matched",false,"reason","NOT_COUNTED",
                    "turnClosed",resolved.turnClosed());
        }
        txn.addTeamScore(teamId,resolved.teamScoreDelta());
        txn.commit();
        wordMemory.record(u.getRoomId(),game.getGameNumber(),teamId,
                game.getTurnId(),actionId,resolved.word(),"guessed",true);
        return Map.of("matched",true,"action","guessed",
                "turnClosed",resolved.turnClosed());
    }

    @Transactional
    public Map<String,Object> skipOnHumanRequest(String sessionId,String speakerUid,
                                         String transcript,String wordActionId) {
        return skipOnHumanRequest(sessionId,speakerUid,transcript,wordActionId,null,null);
    }

    @Transactional
    public Map<String,Object> skipOnHumanRequest(String sessionId,String speakerUid,
                                         String transcript,String wordActionId,
            String expectedTurn,Integer expectedCard) {
        Verified valid=verify(sessionId);
        if("smalltalk".equals(valid.usage().getMode()))
            throw ApiException.of("AI_SMALLTALK_GAME_ACTION_FORBIDDEN",403);
        if (!valid.humanUid().equals(speakerUid))
            throw ApiException.of("AI_ONLY_HUMAN_TEAMMATE_CAN_SKIP",403);
        if(!explicitSkipRequested(transcript))
            throw ApiException.of("AI_SKIP_REQUEST_NOT_CONFIRMED",409);
        if (!wordActionId.matches("^[A-Za-z0-9_-]{6,80}$"))
            throw ApiException.of("AI_WORD_ACTION_ID_INVALID",400);
        MatchSession txn=matches.open(valid.usage().getRoomId());
        MatchState game=txn.state();
        if (!sameCard(game,expectedTurn,expectedCard))
            return Map.of("skipped",false,"reason","WORD_ADVANCED");
        if(game.getPhase()!=MatchPhase.ACTIVE || game.isPaused() ||
                !valid.usage().getBotUid().equals(game.getExplainerUid()))
            throw ApiException.of("AI_NOT_EXPLAINING",409);
        String teamId=game.getCurrentTeamId();
        WordResolved resolved=engine.skip(game,game.getTurnId(),wordActionId);
        txn.commit();
        wordMemory.record(valid.usage().getRoomId(),game.getGameNumber(),teamId,
                game.getTurnId(),wordActionId,resolved.word(),"skipped",
                resolved.outcome()==WordResolved.Outcome.SKIPPED);
        return Map.of("skipped",true,"turnClosed",resolved.turnClosed());
    }

    static boolean explicitSkipRequested(String transcript) {
        String spoken=wordsOnly(transcript);
        if (Pattern.compile("(?:^| )не (?:надо )?(?:пропус|переход|давай|след)").matcher(spoken).find()) return false;
        return Pattern.compile("(?:^| )(?:пропусти|пропускай|пропускаем|следующее слово|след слово|давай след слово|давай следующее слово|давай следующее|следующую карточку|следующую (?:давай )?бумажку|давай другое|давай новое слово|переходи к следующему|перейдем к следующему слову)(?: |$)")
                .matcher(spoken).find();
    }
}
