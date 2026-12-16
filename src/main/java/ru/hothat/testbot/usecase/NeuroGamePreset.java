package ru.hothat.testbot.usecase;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** The match accepts IDs only; players cannot change the dialogue or prompts. */
public enum NeuroGamePreset {
    FRUTINI("frutini","Орбит Фрутини",
        "мы на яхте провисели две недели, и все это время, детка ты жуешь коктейли",
        "Rhythmic, expressive Russian advertising rap. Spoken, NOT sung; accent the rhyme and briefly pause after две недели. Energetic, playful delivery."),
    KETCHUP("ketchup","Любимый кетчуп",
        "Я могууууууу приклеить глаз кенгуру пока течет мой любимый кетчуп",
        "Sing a light, playful Russian advertising jingle a cappella, holding the long vowel in могууууууу. Clear melody, quick natural articulation of the remaining words."),
    SYRUP("syrup","Целебный сироп",
        "я из германии прибыть, сироп целебный привозить",
        "Sing a short comic Russian advertising jingle a cappella with a playful parody German accent, exaggerated rhythm and distinct phrase endings."),
    BOILING("boiling","А вы всё ещё кипятите?",
        "а вы все еще кипятите? тогда мы идем к вам!",
        "Spoken Russian TV advertising: surprised, theatrically emphatic question, a tiny suspense pause, then an upbeat decisive answer. Do not sing.");

    private final String id,title,words,style;
    NeuroGamePreset(String id,String title,String words,String style) {
        this.id=id;this.title=title;this.words=words;this.style=style;
    }
    public String id(){return id;}
    public String title(){return title;}
    public String words(){return words;}
    public static NeuroGamePreset of(String id) {
        for(NeuroGamePreset p:values())if(p.id.equals(id))return p;
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST,"NEURO_GAME_PRESET_INVALID");
    }
    public NeuroScenePlan scene(){
        return new NeuroScenePlan(id,words,10,.35,
            "Photorealistic continuous fixed webcam performance, exactly ten seconds. Use the three photographs only for the same person's identity, hair, clothes, room, lighting and framing. Turn the face toward the camera, make direct eye contact, natural blink and expression. "
            +style+" The only Russian dialogue is «"+words+"». Match the supplied audio exactly, including lips, jaw, rhythm and pauses. Finish the phrase before the end. No additional words, voice, music, props, cuts, captions or other people.",
            "Perform ONLY the supplied Russian text exactly once, without speaking these instructions. "+style+" Complete within nine seconds; no backing music or added words.");
    }
}
