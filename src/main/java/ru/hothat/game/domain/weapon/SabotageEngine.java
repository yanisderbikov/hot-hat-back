package ru.hothat.game.domain.weapon;

import ru.hothat.config.ApiException;
import ru.hothat.game.domain.EffectLock;
import ru.hothat.game.domain.LoadoutRules;
import ru.hothat.game.domain.MatchPhase;
import ru.hothat.game.domain.MatchPlayer;
import ru.hothat.game.domain.MatchState;
import ru.hothat.game.domain.MemeQueue;
import ru.hothat.game.domain.RandomSource;
import ru.hothat.game.domain.SabotageEvent;
import ru.hothat.game.domain.TurnRules;
import ru.hothat.game.domain.Weapon;
import ru.hothat.game.domain.WeaponRegistry;
import ru.hothat.game.domain.WeaponType;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Диверсии: общие правила стрельбы и применение решения обработчика.
 *
 * <p>Раньше это была одна процедура на 220 строк с тринадцатью ветками по
 * строке {@code type} ({@code GameServiceImpl.useSabotage}), и добавление
 * оружия требовало правки в тринадцати с лишним местах (замечание F2 аудита).
 * Здесь общие проверки написаны один раз и читают каталог, а особенное знает
 * только обработчик своего вида.
 */
public final class SabotageEngine {

    private final Clock clock;
    private final RandomSource random;

    public SabotageEngine(Clock clock, RandomSource random) {
        this.clock = clock;
        this.random = random;
    }

    /**
     * Выстрел: проверка общих правил, решение обработчика, списание.
     *
     * @param state    партия; меняется на месте — событие, дорожки, история
     * @param attacker стрелок; меняется на месте — боезапас, обойма, перезарядка
     */
    public SabotageOutcome fire(MatchState state, MatchPlayer attacker, SabotageCommand command) {
        if (command.type() == WeaponType.MASK_KIT_PENOT) {
            throw ApiException.of("WEAPON_INVALID", 400);
        }
        long now = clock.millis();
        Weapon weapon = WeaponRegistry.of(command.type());
        requireShootable(state, attacker, weapon, command.owner(), now);
        String fartId = command.fartEventId();
        if (fartId != null) {
            for (SabotageEvent prior : state.getRecentEvents()) {
                if (fartId.equals(prior.id()) && "fart".equals(prior.type())
                        && attacker.getUid().equals(prior.attackerUid())
                        && state.getGameNumber() == prior.gameNumber()) {
                    return new SabotageOutcome(prior, Map.copyOf(attacker.getArsenal()), attacker.getSabotageCooldownUntil());
                }
            }
        }

        SabotageDecision decision = WeaponHandlers.of(command.type())
                .fire(new SabotageContext(state, attacker, command, now, random));
        SabotageEvent event = decision.event();

        // У владельца негатив и апож не кончаются, но пока заряды есть — тратятся:
        // иначе его панель показывала бы неизрасходованный запас всю партию.
        boolean unlimited = weapon.ownerUnlimited() && command.owner();
        // SCRUM-22: a replacement request only reserves a playback attempt.
        // Deduct its charge after the target confirms real playback, never here.
        if (weapon.type() != WeaponType.REPLACEMENT && weapon.consumesAmmo()
                && (!unlimited || attacker.ammo(weapon.ammoKey()) > 0)) {
            attacker.spend(weapon.ammoKey(), 1);
        }
        if (decision.consumeMeme()) {
            burnMeme(attacker, event.memeId());
        }
        if (!weapon.cooldownExempt()) {
            attacker.setSabotageCooldownUntil(now + WeaponRegistry.COOLDOWN_MS);
        }
        if (weapon.lock() != EffectLock.NONE) {
            state.getLocks().occupy(weapon.lock(), decision.lockUntilMs());
        }
        if (weapon.type() == WeaponType.MASK_KIT_ZHIRIK) {
            state.getLocks().occupy(EffectLock.VOICE, decision.lockUntilMs());
        }
        if (weapon.lock() == EffectLock.REPLACEMENT) {
            // Ход помечен: вторая Подмена в том же ходу невозможна.
            state.getLocks().setReplacementTurnId(state.getTurnId() == null ? "" : state.getTurnId());
        }
        // SCRUM-22: keep the clip for retry if the target goes offline or playback fails.
        // ConfirmReplacementPlaybackUseCase removes it atomically with ammo deduction.
        remember(state, event);
        return new SabotageOutcome(event, Map.copyOf(attacker.getArsenal()), attacker.getSabotageCooldownUntil());
    }

    /**
     * Заказ съёмки Подмены: атакующий снимает объясняющего десять секунд.
     *
     * <p>Проверки здесь свои, более узкие, чем при выстреле. Ни заряд, ни
     * перезарядка, ни отметка «Подмена в этом ходу уже была» съёмке не мешают:
     * слот — это плёнка, а не патрон, тратится он при применении клипа. Иначе
     * брошенная съёмка съедала бы единственный заряд, а снять запас на будущие
     * ходы стало бы невозможно.
     */
    public SabotageEvent orderClip(MatchState state, MatchPlayer attacker, String targetUid) {
        long now = clock.millis();
        Weapon weapon = WeaponRegistry.of(WeaponType.REPLACEMENT);
        if (state.getPhase() != MatchPhase.ACTIVE) {
            throw ApiException.of("ROUND_NOT_ACTIVE", 409);
        }
        if (state.isPaused()) {
            throw ApiException.of("GAME_PAUSED", 409);
        }
        if (!state.sabotageAllowed()) {
            throw ApiException.of("WEAPON_INVALID", 409);
        }
        if (state.getExplainerUid() == null || state.getExplainerUid().isBlank()) {
            throw ApiException.of("EXPLAINER_MISSING", 409);
        }
        if (!state.isPlayer(attacker.getUid())) {
            throw ApiException.of("WEAPON_NOT_ELIGIBLE", 403);
        }
        if (state.activeRoster().contains(attacker.getUid())) {
            throw ApiException.of("ACTIVE_TEAM_CANNOT_ATTACK", 403);
        }
        if (!TurnRules.fitsInTurn(state, now, weapon.minimumTurnRemainingMs())) {
            throw ApiException.of("NOT_ENOUGH_TURN_TIME", 409);
        }
        if (targetUid != null && !targetUid.equals(state.getExplainerUid())) {
            // Кадр уже сменился: снимать надо того, кто объясняет сейчас.
            throw ApiException.of("REPLACEMENT_WRONG_TARGET", 409);
        }
        ReplacementClipRules.dropAbandoned(state, now);
        if (ReplacementClipRules.ownedBy(state, attacker.getUid()) >= ReplacementClipRules.SLOTS) {
            throw ApiException.of("REPLACEMENT_RECORD_LIMIT", 409);
        }
        if (state.getLocks().recordingBusy(attacker.getUid(), now)) {
            throw ApiException.of("REPLACEMENT_RECORD_BUSY", 409);
        }
        return ReplacementClipRules.order(state, attacker, now, random);
    }

    /** A prepared neuro clip is already paid for; only its owner can request this
     * transition after the application service verifies the persisted order. */
    public static boolean neuroRunning(MatchState state,long now) {
        return state.getRecentEvents().stream().anyMatch(e -> "neuro_replacement".equals(e.type())
                && e.gameNumber()==state.getGameNumber() && e.createdAtMs()+e.durationMs()>now);
    }

    public static boolean hasConflictingEffect(MatchState state,long now) {
        for (EffectLock lock: EffectLock.values()) {
            if (state.getLocks().busy(lock,now)) return true;
        }
        return state.getRecentEvents().stream().anyMatch(e -> !SabotageEvent.RECORD_TYPE.equals(e.type())
                && !java.util.Set.of("tomato","egg","banana","meme").contains(e.type())
                && e.gameNumber()==state.getGameNumber() && e.createdAtMs()+Math.max(1000,e.durationMs())>now);
    }

    public static boolean canApplyNeuro(MatchState state,String attacker,String target,long now) {
        return state.neuroAllowed() && state.getPhase()==MatchPhase.ACTIVE && !state.isPaused()
                && state.isNeuroHuman(attacker) && !state.activeRoster().contains(attacker)
                && state.isNeuroHuman(target) && state.activeRoster().contains(target)
                && TurnRules.fitsInTurn(state,now,20000) && !hasConflictingEffect(state,now);
    }

    public SabotageEvent fireNeuro(MatchState state,MatchPlayer attacker,String orderId,String target) {
        long now=clock.millis();
        if (!canApplyNeuro(state,attacker.getUid(),target,now))
            throw ApiException.of("NEURO_GAME_NOT_APPLICABLE",409);
        // Ready orders have their own replacement lock, independent of a previous meme.
        // 10s content with an 8s transport/matte startup margin. No other effect can start.
        long window=18000;
        SabotageEvent event=new SabotageEvent("sab_"+java.util.UUID.randomUUID().toString().replace("-",""),
                "neuro_replacement",null,orderId,state.getTurnId(),attacker.getUid(),attacker.displayName(),
                target,now,window,state.getGameNumber(),null,null,null,null,null,null,null,null,null,null);
        state.getLocks().occupy(EffectLock.REPLACEMENT,now+window);
        attacker.setSabotageCooldownUntil(now+WeaponRegistry.COOLDOWN_MS);
        remember(state,event);
        return event;
    }

    /** Общие правила стрельбы — те, что не зависят от вида оружия. */
    private void requireShootable(MatchState state, MatchPlayer attacker, Weapon weapon,
                                  boolean owner, long now) {
        if (state.getPhase() != MatchPhase.ACTIVE) {
            throw ApiException.of("ROUND_NOT_ACTIVE", 409);
        }
        if (state.isPaused()) {
            throw ApiException.of("GAME_PAUSED", 409);
        }
        if (state.getExplainerUid() == null || state.getExplainerUid().isBlank()) {
            throw ApiException.of("EXPLAINER_MISSING", 409);
        }
        if (weapon.advanced() && !state.isSabotageMode()) {
            // Расширенный арсенал одинаков в реальном и тестовом режиме диверсий.
            throw ApiException.of("WEAPON_INVALID", 409);
        }
        if (weapon.ownerOnly() && !owner) {
            throw ApiException.of("OWNER_ONLY", 403);
        }
        // Kits retain the legacy owner-only classic preview, but are shared in sabotage games.
        if ((weapon.type().code().startsWith("mask_kit3_") || weapon.type()==WeaponType.MASK_KIT_ZHIRIK)
                && !state.isSabotageMode() && !owner) throw ApiException.of("WEAPON_INVALID",409);
        if (!state.isPlayer(attacker.getUid())) {
            throw ApiException.of("WEAPON_NOT_ELIGIBLE", 403);
        }
        if (state.activeRoster().contains(attacker.getUid())) {
            throw ApiException.of("ACTIVE_TEAM_CANNOT_ATTACK", 403);
        }
        if (!weapon.cooldownExempt() && attacker.getSabotageCooldownUntil() > now) {
            throw ApiException.of("WEAPON_COOLDOWN", 429);
        }
        if (neuroRunning(state, now) || (state.getLocks().replacementRunning(now) && !weapon.allowedDuringReplacement())) {
            // Во время Подмены на сцене чужое лицо: другие эффекты сломали бы кадр.
            throw ApiException.of("REPLACEMENT_ACTIVE", 409);
        }
        requireFreeLock(state, weapon, now);
        if (weapon.type() == WeaponType.MASK_KIT_ZHIRIK && state.getLocks().busy(EffectLock.VOICE, now)) {
            throw ApiException.of("VOICE_EFFECT_BUSY", 409);
        }
        if (!TurnRules.fitsInTurn(state, now, weapon.minimumTurnRemainingMs())) {
            throw ApiException.of("NOT_ENOUGH_TURN_TIME", 409);
        }
        boolean unlimited = weapon.ownerUnlimited() && owner;
        if (weapon.consumesAmmo() && !unlimited && attacker.ammo(weapon.ammoKey()) <= 0) {
            throw ApiException.of("NO_AMMO", 409);
        }
    }

    /** Дорожка эффекта занята: две видеодиверсии одновременно не показать. */
    private void requireFreeLock(MatchState state, Weapon weapon, long now) {
        boolean voice=weapon.lock()==EffectLock.VOICE || weapon.type()==WeaponType.MASK_KIT_ZHIRIK;
        if ((voice && state.getLocks().busy(EffectLock.CROCODILE,now))
                || (weapon.lock()==EffectLock.CROCODILE && (state.getLocks().busy(EffectLock.VOICE,now)
                    || state.getLocks().busy(EffectLock.CROCODILE,now))))
            throw ApiException.of("VOICE_EFFECT_BUSY",409);
        switch (weapon.lock()) {
            case VIDEO -> {
                if (state.getLocks().busy(EffectLock.VIDEO, now)) {
                    throw ApiException.of("VIDEO_EFFECT_BUSY", 409);
                }
            }
            case VOICE -> {
                if (state.getLocks().busy(EffectLock.VOICE, now)) {
                    throw ApiException.of("VOICE_EFFECT_BUSY", 409);
                }
            }
            case OVERLAY -> {
                if (state.getLocks().busy(EffectLock.OVERLAY, now)) {
                    throw ApiException.of("OVERLAY_EFFECT_BUSY", 409);
                }
            }
            case REPLACEMENT -> {
                String turnId = state.getTurnId() == null ? "" : state.getTurnId();
                if (!state.getLocks().replacementTurnId().isEmpty()
                        && state.getLocks().replacementTurnId().equals(turnId)) {
                    throw ApiException.of("REPLACEMENT_ALREADY_USED", 409);
                }
                if (state.getLocks().busy(EffectLock.VIDEO, now) || state.getLocks().busy(EffectLock.VOICE, now)
                        || state.getLocks().busy(EffectLock.CROCODILE, now)) {
                    throw ApiException.of("REPLACEMENT_CONFLICT", 409);
                }
            }
            case CROCODILE, NONE -> {
                // Совместимость звука проверена выше.
            }
        }
    }

    private void burnMeme(MatchPlayer attacker, String memeId) {
        MemeQueue queue = LoadoutRules.queue(attacker);
        queue.burn(memeId);
        LoadoutRules.apply(attacker, queue);
        List<String> used = new ArrayList<>(attacker.getUsedMemeIds());
        if (!used.contains(memeId)) {
            used.add(memeId);
        }
        attacker.setUsedMemeIds(used);
    }

    private static boolean retainedByLock(MatchState state, SabotageEvent event, long now) {
        if (event.createdAtMs() + event.durationMs() <= now
                || (state.getTurnStartedAtMs() != null && event.createdAtMs() < state.getTurnStartedAtMs())) return false;
        EffectLock lock = "neuro_replacement".equals(event.type()) ? EffectLock.REPLACEMENT
                : WeaponType.find(event.type()).map(WeaponRegistry::of).map(Weapon::lock).orElse(EffectLock.NONE);
        return lock != EffectLock.NONE && state.getLocks().busy(lock, now);
    }

    private void remember(MatchState state, SabotageEvent event) {
        List<SabotageEvent> recent = new ArrayList<>(state.getRecentEvents());
        recent.add(event);
        List<SabotageEvent> current = new ArrayList<>();
        for (SabotageEvent item : recent) {
            if (item.gameNumber() == state.getGameNumber()) {
                current.add(item);
            }
        }
        if (current.size() > SabotageEvent.RECENT_LIMIT) {
            // Each RVC block and clip download is authorized against these events.
            // Bursts of unlocked projectiles may displace history, never a live lock.
            long now = clock.millis();
            while (current.size() > SabotageEvent.RECENT_LIMIT) {
                int discard = 0;
                while (discard < current.size() - 1 && retainedByLock(state, current.get(discard), now)) {
                    discard++;
                }
                current.remove(discard);
            }
        }
        state.setRecentEvents(current);
        state.setLastEvent(event);
    }
}


