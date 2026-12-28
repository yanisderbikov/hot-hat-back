"""Measure actual jaw openings after the last voiced frame, offline."""
import math
import subprocess
import sys


def quiet_cut(points, start, stop):
    # Mouth aperture normalized by width. Keep the gesture while lips rest.
    seen = 0
    closed = False
    rising = 0
    low = 1.0
    last_safe = start
    for at, ratio in points:
        if ratio is None or not math.isfinite(ratio):
            continue
        seen += 1
        low = min(low, ratio)
        if ratio <= .085:
            closed = True
            last_safe = at
        # Two successive samples prevent a single tracking glitch from
        # truncating a held smile. No voiced frame may ever be removed.
        if ratio > .13 and (ratio > low + .065 or at > start + .19 and not closed):
            rising += 1
            if rising >= 2:
                return max(start, min(stop, last_safe + .025 if closed else at-.10))
        else:
            rising = 0
    if seen < max(1, (stop-start)*10):
        return min(stop, start+.15)
    return stop


def measure(path, start, stop):
    # Vision uses decoded frames only. Avoid probing audio hardware on headless servers.
    sys.modules["sounddevice"] = None
    import mediapipe as mp
    import numpy as np
    from mediapipe.tasks.python import vision, BaseOptions
    options = vision.FaceLandmarkerOptions(base_options=BaseOptions(model_asset_path="/opt/hh/face.task"),
                                           num_faces=1, min_face_detection_confidence=.45)
    with vision.FaceLandmarker.create_from_options(options) as face:
        raw = subprocess.check_output(["ffmpeg","-nostdin","-loglevel","error","-ss",str(start),"-threads","1",
                                       "-i",path,"-an","-t",str(stop-start),"-vf","fps=20,scale=480:270",
                                       "-threads","1","-f","rawvideo","-pix_fmt","rgb24","-"],timeout=6)
        samples = []
        for i, frame in enumerate(np.frombuffer(raw,dtype=np.uint8).reshape((-1,270,480,3))):
            result = face.detect(mp.Image(image_format=mp.ImageFormat.SRGB,data=frame.copy()))
            ratio = None
            if result.face_landmarks:
                pts = result.face_landmarks[0]
                def distance(a,b):
                    return math.hypot((pts[a].x-pts[b].x)*480,(pts[a].y-pts[b].y)*270)
                width = distance(61,291)
                if width >= 12:
                    ratio = distance(13,14)/width
            samples.append((start+i/20,ratio))
    return quiet_cut(samples,start,stop)


if __name__ == "__main__":
    print(measure(sys.argv[1],float(sys.argv[2]),float(sys.argv[3])))
