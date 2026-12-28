"""Zero-cost deterministic tests for a full 60-second owner AI duet."""
import unittest
from duet_liveness import DuetLiveness


def next_action(live, now, *, role="explainer", word="Секрет",
                phase="active", paused=False, deadline_ms=70_000,
                epoch_ms=None, agent_state="listening", user_state="listening"):
    return live.decide(
        now=now, epoch_ms=int(now*1000) if epoch_ms is None else epoch_ms,
        phase=phase, role=role, word=word, paused=paused,
        deadline_ms=deadline_ms, agent_state=agent_state,
        user_state=user_state
    )


class DuetLivenessTests(unittest.TestCase):
    def test_one_recovery_owner_per_clue_and_new_card(self):
        duo = [DuetLiveness(last_activity=0, speed_round=True, fast_duet=True,
                             continuous_explainer=True) for _ in range(2)]
        a,b=duo
        a.card_changed("t","explainer","луна",1,revision=1)
        b.card_changed("t","guesser",None,1,revision=1)
        a.mark_spoke(2)
        b.mark_heard(2)
        self.assertEqual(next_action(b,3,role="guesser"),"make_guess")
        self.assertIsNone(next_action(a,3,word="луна"))
        b.mark_spoke(3.3)
        a.mark_heard(3.3)
        self.assertEqual(next_action(a,4.4,word="луна"),"give_hint")
        self.assertIsNone(next_action(b,4.4,role="guesser"))
        b.card_changed("t","guesser",None,4.6,revision=2)
        self.assertIsNone(next_action(b,10,role="guesser"))

    def test_production_continuous_explainer_provides_hints_within_two_seconds(self):
        live=DuetLiveness(last_activity=0,speed_round=True,
                          continuous_explainer=True)
        live.card_changed("turn","explainer","огненная шляпа",0)
        self.assertIsNone(next_action(live,1.6,word="огненная шляпа"))
        self.assertEqual(next_action(live,1.8,word="огненная шляпа"),"give_hint")
        live.pending=False
        live.mark_spoke(2.0)
        # Never talk over the guessing teammate, including mid-utterance.
        self.assertIsNone(next_action(live,4.0,word="огненная шляпа",
                                      user_state="speaking"))
        live.mark_heard(4.1)
        self.assertIsNone(next_action(live,4.8,word="огненная шляпа"))
        self.assertEqual(next_action(live,5.6,word="огненная шляпа"),"give_hint")

    def test_production_duet_explainer_yields_during_peer_speech_then_resumes(self):
        live=DuetLiveness(last_activity=0,speed_round=True,fast_duet=True,
                          continuous_explainer=True)
        live.card_changed("turn","explainer","маяк",0)
        self.assertIsNone(next_action(live,2.0,word="маяк",
                                      user_state="speaking"))
        self.assertEqual(next_action(live,2.0,word="маяк"),"give_hint")
        live.pending=False
        live.mark_spoke(2.3)
        live.mark_heard(5.0)
        self.assertIsNone(next_action(live,5.3,word="маяк"))
        self.assertEqual(next_action(live,6.0,word="маяк"),"give_hint")

    def test_explainer_restarts_hint_after_five_and_half_seconds_of_silence(self):
        live=DuetLiveness(last_activity=0)
        live.card_changed("turn-1","explainer","Метеорит",0)
        self.assertIsNone(next_action(live,5.1,word="Метеорит"))
        self.assertEqual(next_action(live,5.6,word="Метеорит"),"give_hint")
        self.assertIsNone(next_action(live,8,word="Метеорит"))
        live.pending=False
        self.assertIsNone(next_action(live,12.8,word="Метеорит"))
        self.assertEqual(next_action(live,13.4,word="Метеорит"),"give_hint")

    def test_explainer_moves_faster_after_an_incorrect_guess_without_interrupting(self):
        live=DuetLiveness(last_activity=0)
        live.card_changed("turn-1","explainer","Парус",0)
        live.mark_spoke(1.0)
        live.mark_heard(4.0)
        self.assertIsNone(next_action(live,7.8,word="Парус"))
        self.assertIsNone(next_action(live,8.2,word="Парус",
                                      user_state="speaking"))
        self.assertEqual(next_action(live,8.2,word="Парус"),"give_hint")
        live.pending=False
        live.mark_spoke(9.0)
        # Once the explainer starts speaking, the last peer guess no longer
        # controls prompt pacing. No redundant prompt on the new hint.
        self.assertIsNone(next_action(live,13.5,word="Парус"))
        self.assertEqual(next_action(live,16.0,word="Парус"),"give_hint")

    def test_guesser_first_requests_hint_then_guesses_only_after_hearing_peer(self):
        live=DuetLiveness(last_activity=0)
        live.card_changed("turn-1","guesser",None,0)
        self.assertIsNone(next_action(live,7.2,role="guesser",word=None))
        self.assertEqual(next_action(live,7.8,role="guesser",word=None),"request_hint")
        live.pending=False
        live.mark_heard(14)
        self.assertIsNone(next_action(live,21,role="guesser",word=None))
        self.assertEqual(next_action(live,22.2,role="guesser",word=None),"make_guess")
        self.assertEqual(live.prompts_without_voice,1)

    def test_guesser_only_reacts_once_per_new_teammate_clue(self):
        live=DuetLiveness(last_activity=0,fast_duet=True,speed_round=True)
        live.card_changed("turn","guesser",None,0,revision=1)
        self.assertEqual(next_action(live,3,role="guesser",word=None),
                         "request_hint")
        live.pending=False
        self.assertIsNone(next_action(live,10,role="guesser",word=None),
                          "Never spam a second hint request without teammate audio")
        live.mark_heard(11)
        self.assertEqual(next_action(live,14,role="guesser",word=None),
                         "make_guess")
        live.pending=False
        self.assertIsNone(next_action(live,20,role="guesser",word=None),
                          "Do not guess repeatedly from the same single clue")
        live.mark_heard(21)
        self.assertEqual(next_action(live,24,role="guesser",word=None),
                         "make_guess")

    def test_guesser_card_revision_resets_dialogue_without_secret(self):
        live=DuetLiveness(last_activity=0,fast_duet=True,speed_round=True)
        live.card_changed("turn","guesser",None,0,revision=2)
        self.assertEqual(next_action(live,3,role="guesser",word=None),
                         "request_hint")
        live.pending=False
        live.card_changed("turn","guesser",None,5,revision=3)
        self.assertEqual(live.card_key,("turn","guesser",None,3))
        self.assertEqual(live.hint_requests_this_card,0)
        self.assertEqual(next_action(live,9,role="guesser",word=None),
                         "request_hint")

    def test_real_speech_resets_recovery_budget_even_during_long_turn(self):
        live=DuetLiveness(last_activity=0)
        live.card_changed("turn-1","explainer","Трамвай",0)
        self.assertEqual(next_action(live,7),"give_hint")
        live.pending=False
        live.mark_spoke(10)
        self.assertEqual(live.prompts_without_voice,0)
        self.assertEqual(next_action(live,17.8),"give_hint")

    def test_thinking_speaking_and_partner_speech_are_not_interrupted(self):
        live=DuetLiveness(last_activity=0)
        live.card_changed("turn-1","explainer","Самолёт",0)
        self.assertIsNone(next_action(live,12,agent_state="speaking"))
        self.assertIsNone(next_action(live,11.8,agent_state="thinking"))
        self.assertEqual(next_action(live,12.5,agent_state="thinking"),"reset_give_hint")
        live.pending=False
        self.assertIsNone(next_action(live,12.8,user_state="speaking"))
        live.mark_heard(13)
        self.assertIsNone(next_action(live,18))

    def test_guesser_recovers_from_stuck_thinking_without_guessing_secret(self):
        live=DuetLiveness(last_activity=0)
        live.card_changed("turn-1","guesser",None,0)
        self.assertIsNone(next_action(live,11.8,role="guesser",word=None,
                                      agent_state="thinking"))
        self.assertEqual(next_action(live,12.3,role="guesser",word=None,
                                     agent_state="thinking"),"reset_request_hint")
        live.pending=False
        live.mark_heard(16.0)
        self.assertEqual(next_action(live,28.2,role="guesser",word=None,
                                     agent_state="thinking"),"reset_make_guess")

    def test_fast_duet_recovers_quickly_but_only_when_both_bots_are_idle(self):
        duo=DuetLiveness(last_activity=0,fast_duet=True)
        duo.card_changed("turn-1","explainer","Парус",0)
        self.assertIsNone(next_action(duo,3.4,word="Парус"))
        self.assertIsNone(next_action(duo,4.0,word="Парус",
                                      user_state="speaking"))
        self.assertEqual(next_action(duo,4.0,word="Парус"),"give_hint")
        duo.pending=False
        duo.mark_spoke(5.0)
        duo.mark_heard(6.0)
        self.assertIsNone(next_action(duo,8.0,word="Парус"))
        self.assertIsNone(next_action(duo,8.7,word="Парус"))
        self.assertEqual(next_action(duo,9.6,word="Парус"),"give_hint")

        guess=DuetLiveness(last_activity=0,fast_duet=True)
        guess.card_changed("turn-1","guesser",None,0)
        self.assertIsNone(next_action(guess,4.0,role="guesser",word=None))
        self.assertEqual(next_action(guess,4.3,role="guesser",
                                     word=None),"request_hint")
        guess.pending=False
        guess.mark_heard(5.0)
        self.assertIsNone(next_action(guess,8.0,role="guesser",word=None))
        self.assertEqual(next_action(guess,10.0,role="guesser",
                                     word=None),"make_guess")

        ordinary=DuetLiveness(last_activity=0)
        ordinary.card_changed("turn-1","explainer","Парус",0)
        self.assertIsNone(next_action(ordinary,4.0,word="Парус"))
        self.assertEqual(next_action(ordinary,5.6,word="Парус"),"give_hint")

    def test_fast_duet_stuck_thinking_recovers_without_cutting_live_speech(self):
        duo=DuetLiveness(last_activity=0,fast_duet=True)
        duo.card_changed("turn-1","explainer","Корабль",0)
        self.assertIsNone(next_action(duo,7.9,agent_state="thinking"))
        self.assertEqual(next_action(duo,8.2,agent_state="thinking"),
                         "reset_give_hint")
        duo.pending=False
        self.assertIsNone(next_action(duo,10,agent_state="speaking"))
        self.assertIsNone(next_action(duo,10,user_state="speaking"))

    def test_liveness_stops_before_turn_ends_or_on_pause(self):
        live=DuetLiveness(last_activity=0)
        live.card_changed("turn-1","explainer","Компас",0)
        self.assertIsNone(next_action(live,22,phase="turn_intro"))
        self.assertIsNone(next_action(live,22,paused=True))
        self.assertIsNone(next_action(live,22,deadline_ms=23_900))
        # Four seconds are still valuable in a speed round.
        self.assertEqual(next_action(live,22,deadline_ms=26_000),"give_hint")
        live.pending=False
        live.mark_spoke(22.1)
        self.assertIsNone(next_action(live,24,deadline_ms=25_500))
        self.assertEqual(next_action(live,30,deadline_ms=60_000),"give_hint")

    def test_at_most_three_unanswered_prompts_before_paid_session_abort(self):
        live=DuetLiveness(last_activity=0)
        live.card_changed("turn-1","explainer","Солнце",0)
        for when in (7.0,15.0,23.0):
            self.assertEqual(next_action(live,when),"give_hint")
            live.pending=False
        self.assertEqual(next_action(live,31.0),"failed")
        self.assertEqual(live.prompts_without_voice,3)

    def test_solo_explainer_can_retry_more_than_duet_without_endless_requests(self):
        live=DuetLiveness(last_activity=0,max_prompts_without_voice=8)
        live.card_changed("solo-turn","explainer","Гора",0)
        for i in range(8):
            now=6+i*8
            self.assertEqual(next_action(live,now,word="Гора",
                                         deadline_ms=90_000),"give_hint")
            live.pending=False
        self.assertEqual(next_action(live,70,word="Гора",
                                     deadline_ms=90_000),"failed")

    def test_next_word_rearms_recovery_without_leaking_secret_to_guesser(self):
        live=DuetLiveness(last_activity=0)
        live.card_changed("turn-1","explainer","Солнце",0)
        self.assertEqual(next_action(live,7),"give_hint")
        live.card_changed("turn-1","explainer","Луна",10)
        self.assertEqual(live.prompts_without_voice,0)
        self.assertIsNone(next_action(live,11,word="Луна"))
        self.assertEqual(next_action(live,17,word="Луна"),"give_hint")
        guess=DuetLiveness(last_activity=0)
        guess.card_changed("turn-1","guesser",None,0)
        self.assertEqual(guess.card_key,("turn-1","guesser",None))


if __name__=="__main__":
    unittest.main()


class LiveSixtySecondCadenceTests(unittest.TestCase):
    def test_human_ai_explainer_resumes_after_short_silence(self):
        live=DuetLiveness(last_activity=0, speed_round=True)
        live.card_changed("turn-1","explainer","Планета",0,revision=1)
        self.assertIsNone(next_action(live,2.9,word="Планета"))
        self.assertEqual(next_action(live,3.3,word="Планета"),"give_hint")
        live.pending=False
        live.mark_spoke(4.0)
        live.mark_heard(5.0)
        self.assertIsNone(next_action(live,6.9,word="Планета"))
        self.assertEqual(next_action(live,7.1,word="Планета"),"give_hint")

    def test_two_ai_resume_with_minimal_gap_after_wrong_guess(self):
        live=DuetLiveness(last_activity=0,speed_round=True,fast_duet=True)
        live.card_changed("turn-1","explainer","Волна",0,revision=1)
        self.assertEqual(next_action(live,2.4,word="Волна"),"give_hint")
        live.pending=False
        live.mark_spoke(3.0)
        live.mark_heard(4.0)
        self.assertIsNone(next_action(live,5.1,word="Волна",
                                      user_state="speaking"))
        self.assertEqual(next_action(live,5.3,word="Волна"),"give_hint")

    def test_repeated_word_spelling_still_resets_liveness_revision(self):
        live=DuetLiveness(last_activity=0,speed_round=True)
        live.card_changed("turn-1","explainer","Магнит",5,revision=2)
        live.pending=True
        live.card_changed("turn-1","explainer","Магнит",6,revision=3)
        self.assertEqual(live.prompts_without_voice,0)
        self.assertFalse(live.pending)
        self.assertEqual(live.card_key,("turn-1","explainer","Магнит",3))
