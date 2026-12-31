"""Game-clock simulations. No network, microphone, credentials or inference."""
import json
import unittest
from types import SimpleNamespace
from unittest.mock import patch

from distractions import GameDistractions, KITS, VOICES, SIGHTS


NOW = 100_000


def event(kind, key="a", at=NOW, target="e", duration=18000, label=""):
    return dict(id=key, type=kind, targetUid=target, at=at, until=at+duration, label=label)


def state(*events, role="guesser", **extra):
    return dict({"mode": "game", "phase": "active", "roomId": "r", "turnId": "t",
                 "gameNumber": 5, "deadlineMs": NOW+60000, "cardRevision": 0,
                 "role": role, "distractions": list(events)}, **extra)


def packet(text="Четыре лапы", sender="e", **extra):
    data = {"hotHatEvent": "crocodile-caption", "roomId": "r", "gameNumber": 5,
            "turnId": "t", "targetUid": "e", "sequence": 1, "text": text}
    return SimpleNamespace(topic="hot-hat-game-state", participant=SimpleNamespace(identity=sender),
                           data=json.dumps(dict(data, **extra)).encode())


def seat(role="guesser", duo=False):
    return GameDistractions(*(("g", "e") if role == "guesser" else ("e", "g")), duo, "Рублиша")


class DistractionTest(unittest.TestCase):
    def test_crocodile_turns_off_only_the_guessers_direct_input(self):
        for duo in (False, True):
            for role in ("explainer", "guesser"):
                bot = seat(role, duo)
                bot.observe(state(event("crocodile"), role=role), NOW)
                self.assertEqual(role=="guesser", bot.muted(NOW))
                self.assertEqual(role=="guesser", bot.receive(packet(), NOW))
                self.assertFalse(bot.muted(NOW+18000))

    def test_do_not_take_room_data_as_authorization(self):
        bot = seat()
        bot.observe(state(), NOW)
        self.assertFalse(bot.receive(packet(), NOW))
        bot.observe(state(event("crocodile")), NOW)
        for other in (packet(sender="x"), packet(gameNumber=6), packet(targetUid="x"),
                      packet(roomId="x"), packet(turnId="old"), packet(reverse=True),
                      packet(sequence=True), packet(sequence=0), packet(text="!"*2201),
                      packet(hotHatEvent="sabotage"), packet(cardRevision=1)):
            self.assertFalse(bot.receive(other, NOW))
        bad = packet()
        for body in (b"[1]", b"{", b"\xff", b"*"*17000, None):
            bad.data=body
            self.assertFalse(bot.receive(bad, NOW))
        other=packet()
        other.topic="hot-hat-game-secret"
        self.assertFalse(bot.receive(other, NOW))
        self.assertTrue(bot.receive(packet(), NOW))
        self.assertFalse(bot.receive(packet("Космос"), NOW))
        self.assertFalse(bot.receive(packet(sequence=2), NOW))
        self.assertFalse(bot.receive(packet(sequence=3), NOW+18000))

    def test_wait_for_typing_and_answer_once_per_clue(self):
        bot = seat(duo=True)
        bot.observe(state(event("crocodile")), NOW)
        bot.receive(packet("Боль"), NOW)
        bot.receive(packet("Большие уши", sequence=2,cardRevision=0), NOW+400)
        self.assertIsNone(bot.take(NOW+565, True)[1])
        self.assertIsNone(bot.take(NOW+900, False)[1])
        prompt=bot.take(NOW+1100, True)[1]
        self.assertIn("большие уши", prompt)
        self.assertNotIn("Боль»",prompt)
        self.assertFalse(bot.receive(packet("Большие уши!",sequence=3,cardRevision=0), NOW+1230))
        self.assertIsNone(bot.take(NOW+3000, True)[1])
        bot.receive(packet("Большие уши и хобот", sequence=4,cardRevision=0), NOW+3150)
        self.assertIn("хобот", bot.take(NOW+4050,True)[1])
        self.assertIsNone(bot.take(NOW+5000,True)[1])

    def test_no_guess_from_attention_and_no_fabrication_while_waiting(self):
        bot=seat()
        bot.observe(state(event("crocodile")), NOW)
        self.assertIsNone(bot.take(NOW+1200,True)[1])
        self.assertIn("попроси", bot.take(NOW+2000,True)[1])
        self.assertIsNone(bot.take(NOW+4300,True)[1])
        bot.receive(packet("Слушай!"), NOW+4500)
        self.assertIsNone(bot.take(NOW+5200,True)[1])
        bot.receive(packet("Слушай! С ним ловят рыбу",sequence=2), NOW+5600)
        self.assertIn("рыбу",bot.take(NOW+6600,True)[1])

    def test_switch_drops_pending_caption_and_removes_human_rolling_prefix(self):
        for duo in (False, True):
            bot=seat(duo=duo)
            fx=event("crocodile")
            bot.observe(state(fx), NOW)
            bot.receive(packet("Длинный хвост"), NOW+1)
            bot.observe(state(fx,cardRevision=1), NOW+100)
            self.assertIsNone(bot.take(NOW+800, True)[1])
            self.assertFalse(bot.receive(packet("старое",sequence=2,cardRevision=0), NOW+850))
            new=packet("Плавники",sequence=3,cardRevision=1) if duo else packet(
                "Длинный хвост Плавники",sequence=3)
            self.assertTrue(bot.receive(new,NOW+900))
            thought=bot.take(NOW+1550,True)[1]
            self.assertIn("плавники",thought)
            self.assertNotIn("хвост",thought)

    def test_reverse_is_actually_reversed_and_slower(self):
        bot=seat()
        bot.observe(state(event("voice_apozh")), NOW)
        self.assertFalse(bot.receive(packet(),NOW))
        self.assertTrue(bot.receive(packet("На стене",reverse=True),NOW))
        self.assertIsNone(bot.take(NOW+700,True)[1])
        self.assertIn("енетс ан",bot.take(NOW+1050,True)[1])
        bot.observe(state(),NOW+18010)
        self.assertFalse(bot.muted(NOW+18010))
        self.assertIsNone(bot.reader)

    def test_projectiles_follow_impact_overlap_and_restore_without_new_poll(self):
        for duo in (False,True):
            bot=seat(duo=duo)
            shots=[event(t,str(i),NOW+1250+i*900,duration=2000)
                   for i,t in enumerate(("egg","tomato","banana"))]
            for elapsed in (0,1249,1250,2100,3050,3251,5049,5050):
                bot.observe(state(*shots), NOW+elapsed)
                self.assertEqual(bot.muted(NOW+elapsed),1250<=elapsed<5050)
            self.assertFalse(bot.muted(NOW+5300))
            speaker=seat("explainer",duo)
            speaker.observe(state(*shots,role="explainer"), NOW+3050)
            self.assertFalse(speaker.muted(NOW+3050))

    def test_no_stuck_mute_or_stale_utterances(self):
        for change in ({"phase":"appeal"},{"mode":"awards"},{"isPaused":True},
                       {"scriptedPartner":True},{"role":"unselected"},{"deadlineMs":NOW+1}):
            bot=seat()
            bot.observe(state(event("crocodile")),NOW)
            bot.receive(packet(),NOW)
            bot.observe(state(event("crocodile"),**change),NOW+100)
            self.assertFalse(bot.muted(NOW+900))
            self.assertEqual(bot.take(NOW+900,True),(None,None))
        bot=seat()
        bot.observe(state(event("egg")),NOW)
        bot.observe(state(turnId="next"),NOW+10)
        self.assertFalse(bot.muted(NOW+20))
        bot.observe(state(event("crocodile",target="x")),NOW+30)
        self.assertFalse(bot.muted(NOW+35))

    @patch("distractions.zlib.crc32",return_value=0)
    def test_one_seat_per_aside_two_slots_per_turn_with_gap(self,_):
        for role in ("guesser","explainer"):
            bot=seat(role,True)
            notes=[]
            for i in range(0,55000,1000):
                now=NOW+i
                fx=event("write",str(i),now,label="Красавчик")
                for _poll in range(3):
                    bot.observe(state(fx,role=role),now)
                    note,reply=bot.take(now,True)
                    self.assertIsNone(reply)
                    if note: notes.append(i)
            self.assertEqual(notes,[0,16000] if role=="explainer" else [])
            self.assertEqual(bot.count,2)

    @patch("distractions.zlib.crc32",return_value=0)
    def test_voice_kit_ink_and_meme_know_the_actual_effect_without_forced_speech(self,_):
        for kind,name in {**VOICES,**KITS,"write":"Опа","meme":"Опа",**SIGHTS}.items():
            bot=seat()
            fx=event(kind,label="Опа")
            bot.observe(state(fx),NOW)
            if kind=="meme":
                self.assertIsNone(bot.take(NOW,True)[0])
                bot.observe(state(fx),NOW+1400)
            scene,reply=bot.take(NOW+1500,True)
            self.assertIn(name,scene)
            self.assertIsNone(reply)
            self.assertTrue(0.2<=bot.hesitation(NOW+1550)<0.45)
            self.assertEqual(bot.hesitation(NOW+1550),0)
            bot.observe(state(fx),NOW+2000)
            self.assertEqual(bot.take(NOW+2000,True),(None,None))

    @patch("distractions.zlib.crc32",return_value=0)
    def test_barrage_is_one_event_not_three_and_expires(self,_):
        bot=seat("explainer")
        effects=[event("banana",str(i),NOW+300*i,duration=2000) for i in range(4)]
        for i in (0,300,600,900):
            bot.observe(state(*effects,role="explainer"),NOW+i)
            note,reply=bot.take(NOW+i,True)
            self.assertEqual(bool(note),i==600)
            self.assertIsNone(reply)
        self.assertEqual(bot.hesitation(NOW+4000),0)

    @patch("distractions.zlib.crc32",return_value=0)
    def test_pending_sight_never_spills_into_next_card_or_final_seconds(self,_):
        bot=seat()
        fx=event("write",target="g",label="Привет")
        bot.observe(state(fx),NOW)
        self.assertEqual(bot.take(NOW+100,False),(None,None))
        bot.observe(state(fx,cardRevision=1),NOW+300)
        self.assertEqual(bot.take(NOW+800,True),(None,None))
        self.assertFalse(bot.hesitation(NOW+800))
        bot=seat()
        bot.observe(state(fx,deadlineMs=NOW+4500),NOW)
        self.assertEqual(bot.take(NOW+300,True),(None,None))
        self.assertFalse(bot.hesitation(NOW+300))

