package ru.hothat.testbot.usecase;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** Fixed advertising scenes and the bounded player-authored scene. */
public enum NeuroGamePreset {
    FRUTINI("frutini","Орбит Фрутини",
        "мы на яхте провисели две недели, и все это время, детка ты жуешь коктейли",
        "Rhythmic, expressive Russian advertising rap. Spoken, NOT sung; accent the rhyme and briefly pause after две недели. Energetic, playful delivery.",
        "With a relaxed confident smile, gently bob the head and shoulders to the beat and make one small open-hand rap accent on the last rhyme."),
    KETCHUP("ketchup","Любимый кетчуп",
        "Я могууууууу приклеить глаз кенгуру пока течет мой любимый кетчуп",
        "Sing a light, playful Russian advertising jingle a cappella, holding the long vowel in могууууууу. Clear melody, quick natural articulation of the remaining words.",
        "Sway the shoulders gently to the tune, lift eyebrows on the sustained vowel and make one small presenting gesture with an open palm, as if showing something beside the plate."),
    SYRUP("syrup","Целебный сироп",
        "я из германии прибыть, сироп целебный привозить",
        "Sing a short comic Russian advertising jingle a cappella with a playful parody German accent, exaggerated rhythm and distinct phrase endings.",
        "A jaunty theatrical salesman: lightly bounce the shoulders in time, tilt the head with a proud little smile and raise one hand in a compact presenting gesture on the second phrase."),
    BOILING("boiling","А вы всё ещё кипятите?",
        "а вы все еще кипятите? тогда мы идем к вам!",
        "Spoken Russian TV advertising: surprised, theatrically emphatic question, a tiny suspense pause, then an upbeat decisive answer. Do not sing.",
        "Lean slightly toward the webcam with raised eyebrows during the question. On the answer, smile and point briefly toward the viewer with one index finger, like the confident TV presenter."),
    CUSTOM("custom","Свой сценарий","","","");

    private final String id,title,words,style,movement;
    NeuroGamePreset(String id,String title,String words,String style,String movement) {
        this.id=id;this.title=title;this.words=words;this.style=style;this.movement=movement;
    }
    public String id(){return id;}
    public String title(){return title;}
    public String words(){return words;}
    public static NeuroGamePreset of(String id) {
        for(NeuroGamePreset p:values())if(p.id.equals(id))return p;
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"NEURO_GAME_PRESET_INVALID");
    }
    public NeuroScenePlan scene(){return scene(null);}
    public NeuroScenePlan scene(String scenario){
        if(this==CUSTOM)return NeuroGameCustomScene.plan(scenario);
        if(scenario!=null&&!scenario.isBlank())
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"NEURO_GAME_PRESET_IMMUTABLE");
        return new NeuroScenePlan(id,words,10,.35,
            "Photorealistic continuous fixed webcam performance, exactly ten seconds. Use the three photographs only for the same person's identity, hair, clothes, room, lighting and framing. Turn the face toward the camera, make direct eye contact, natural blink and expression. "
            +movement+" Keep the gestures compact, synchronized with speech and within the webcam crop; never create props. "
            +style+" The only Russian dialogue is «"+words+"». Match the supplied audio exactly, including lips, jaw, rhythm and pauses. Every articulated syllable MUST have matching audible speech or singing in the supplied audio. During silent pauses and after the last audible syllable, keep lips naturally closed and jaw relaxed. Use ONLY eyes, eyebrows, shoulders and hands for silent reactions. Never mime, whisper, repeat the line, mouth unrelated words or continue speaking after the audio ends. Finish with a closed-mouth reaction. No additional words, voice, music, props, cuts, captions or other people.",
            "Perform ONLY the supplied Russian text exactly once, without speaking these instructions. "+style+" Use a natural expressive pace across the available time, finish within nine seconds; no backing music or added words.");
    }
}

