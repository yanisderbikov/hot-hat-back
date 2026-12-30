package ru.hothat.game.usecase;

import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.hothat.config.ApiException;
import ru.hothat.config.HotHatUser;
import ru.hothat.game.api.dto.SabotageEventResponseDTO;
import ru.hothat.game.api.dto.UseWeaponRequestDTO;
import ru.hothat.game.domain.MatchPlayer;
import ru.hothat.game.domain.WeaponType;
import ru.hothat.game.domain.weapon.MemeMedia;
import ru.hothat.game.domain.weapon.YoutubeMemeClip;
import ru.hothat.game.domain.weapon.SabotageCommand;
import ru.hothat.game.domain.weapon.SabotageEngine;
import ru.hothat.game.domain.weapon.SabotageOutcome;
import ru.hothat.game.port.MemeCatalogPort;
import ru.hothat.game.store.MatchSession;
import ru.hothat.game.store.MatchStore;

/**
 * Применить оружие.
 *
 * <p>Один сценарий на все тринадцать видов. Ветвления по виду оружия здесь
 * нет: его делает реестр обработчиков в домене, а контроллер и вовсе видит
 * только перечисление. Раньше на этом месте был {@code switch} по строке из
 * тела запроса и тринадцать с лишним мест правки на каждое новое оружие
 * (замечание F2 аудита).
 *
 * <p>Метаданные ролика читаются до входа в домен: правилам нужна только
 * длительность, а библиотека мемов — чужая область за сетью.
 */
@Service
@RequiredArgsConstructor
public class UseWeaponUseCase {

    private final MatchStore matchStore;
    private final SabotageEngine sabotage;
    private final MemeCatalogPort memes;
    private final MatchViewAssembler views;
    private final ApplicationEventPublisher events;
    private final ru.hothat.testbot.api.VoiceModelGateway voiceModels;

    /** Trusted timer only. Recheck the turn under the same lock as a human shot. */
    @Transactional
    public boolean tryBotShot(String roomId,String turn,String uid,WeaponType type,int slot){
        if(!ru.hothat.ai.AiVoiceSeatPolicy.isAi(uid)||!AiSabotageScheduler.playable(type))return false;
        MatchSession tx=matchStore.open(roomId);
        var g=tx.state();
        if(!g.isSabotageMode() || g.isRanked() || !turn.equals(g.getTurnId()) ||
                g.getTurnStartedAtMs()==null || g.activeRoster().contains(uid) || !g.isPlayer(uid))return false;
        long since=g.getTurnStartedAtMs();
        var shots=g.getRecentEvents().stream().filter(e->e.createdAtMs()>=since
                && ru.hothat.ai.AiVoiceSeatPolicy.isAi(e.attackerUid())).toList();
        if(shots.size()>slot || shots.stream().anyMatch(e->e.createdAtMs()+13500>System.currentTimeMillis()))return false;
        var attacker=tx.player(uid);
        String meme=null;
        MemeMedia media=null;
        if(type==WeaponType.MEME){
            if(attacker.getAvailable().isEmpty())return false;
            meme=attacker.getAvailable().get(0);
            media=memes.find(meme).orElse(null);
            if(media==null)return false;
        }
        String profile=ru.hothat.testbot.api.VoiceModelGateway.profileForWeapon(type.code());
        if(profile!=null)voiceModels.requireAvailable(profile);
        var random=java.util.concurrent.ThreadLocalRandom.current();
        var outcome=sabotage.fire(g,attacker,new SabotageCommand(type,uid,meme,null,
                random.nextDouble(.21,.8),random.nextDouble(.2,.65),media,false));
        tx.commit();
        events.publishEvent(new MatchEvents.SabotageApplied(roomId,outcome.event()));
        return true;
    }

    @PreAuthorize("@gameAuthz.isPlayer(#roomId)")
    @Transactional
    public SabotageEventResponseDTO run(HotHatUser user, String roomId, UseWeaponRequestDTO request) {
        String voiceProfile=ru.hothat.testbot.api.VoiceModelGateway.profileForWeapon(request.type().code());
        if(voiceProfile!=null){
            voiceModels.requireAvailable(voiceProfile);
        }
        MemeMedia media = null;
        if (request.type() == WeaponType.MEME) {
            String memeId = request.memeId() == null ? "" : request.memeId().trim();
            // In-game YouTube shots are ephemeral. Treat the strict server-
            // validated clip descriptor as media, without reading or writing S3
            // or requiring a pre-uploaded meme library entry.
            if (YoutubeMemeClip.isYoutubeId(memeId)) {
                media = YoutubeMemeClip.parse(memeId)
                        .orElseThrow(() -> ApiException.of("MEME_NOT_FOUND", 404));
            } else {
                media = memes.find(memeId)
                        .orElseThrow(() -> ApiException.of("MEME_NOT_FOUND", 404));
            }
        }
        MatchSession session = matchStore.open(roomId);
        MatchPlayer attacker = session.player(user.uid());
        SabotageCommand command = new SabotageCommand(request.type(), user.uid(),
                request.memeId() == null ? null : request.memeId().trim(),
                request.clipId() == null ? null : request.clipId().trim(),
                request.x(), request.y(), media, user.owner(), request.fartNonce());
        SabotageOutcome outcome = sabotage.fire(session.state(), attacker, command);
        session.commit();
        // Рассылка — после фиксации: до неё диверсии ещё не случилось.
        events.publishEvent(new MatchEvents.SabotageApplied(roomId, outcome.event()));
        return new SabotageEventResponseDTO(views.event(outcome.event()), views.arsenal(attacker));
    }
}


