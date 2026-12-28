"""Trim a confidently recognized phrase. Never truncate at an arbitrary word count."""
import json
import re
import subprocess
import sys
from difflib import SequenceMatcher


def choose(words, expected, preset):
    target = re.findall(r"[а-я0-9]+", expected.lower().replace("ё", "е"))
    if not words or len(target) < 2 or re.search("[a-z]", expected, re.I):
        return None
    said = [x["word"].replace("ё", "е") for x in words]
    # Match a complete phrase including its last word. An extra instruction
    # after it or a second copy is not part of the dialogue.
    matches = []
    for i in range(len(said)):
        for j in range(i + max(2, len(target)-2), min(i+len(target)+2, len(said))+1):
            if said[j-1] != target[-1]:
                continue
            ratio = SequenceMatcher(None, " ".join(target), " ".join(said[i:j])).ratio()
            if ratio >= (0.76 if preset=="boiling" else 0.87):
                matches.append((ratio, -i, -j))
    if not matches:
        if len(said) > max(len(target)+4, len(target)*1.6):
            raise ValueError("unexpected speech")
        return None
    _, a, b = max(matches)
    start = max(0, words[-a]["start"]-.12) if a else 0
    end = words[-b-1]["end"]+.16
    if -b < len(words):
        end = min(end, (words[-b]["start"]+words[-b-1]["end"])/2)
    return start, end


def main():
    from vosk import KaldiRecognizer, Model, SetLogLevel
    SetLogLevel(-1)
    source, output, preset, stage = sys.argv[1:]
    expected = sys.stdin.read()
    args = ["ffmpeg","-loglevel","error","-nostdin","-y","-threads","1",
            "-i",source,"-t","40","-ac","1","-vn"]
    pcm = subprocess.check_output(args+["-ar","16000","-f","s16le","-"],timeout=10)
    model = Model("/opt/hh/vosk-model-small-ru-0.22")
    rec = KaldiRecognizer(model, 16000)
    rec.SetWords(True)
    words = []
    for at in range(0,len(pcm),6000):
        if rec.AcceptWaveform(pcm[at:at+6000]):
            words.extend(json.loads(rec.Result()).get("result",[]))
    words.extend(json.loads(rec.FinalResult()).get("result",[]))
    try:
        cut = choose(words,expected,preset)
    except ValueError:
        return 2
    if cut is None:
        # Short names and intentional nonsense words are often unknown to ASR.
        # Never replace what the player wrote with the recognizer's guess.
        if len(expected.split()) <= 2 and len(words)>5:
            return 2
        return 0
    start, end = cut
    if start or end+.10 < len(pcm)/32000:
        subprocess.run(args+["-af",f"atrim=start={start}:end={end},asetpts=PTS-STARTPTS",
                             "-ar","24000","-c:a","pcm_s16le",output],check=True,timeout=8)
    return 0


if __name__ == "__main__":
    sys.exit(main())
