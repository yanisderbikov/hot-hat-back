FROM maven:3.9.9-eclipse-temurin-21 AS build
WORKDIR /app
# FFmpeg is required by the free mock-provider integration tests at build time.
RUN apt-get update && apt-get install -y --no-install-recommends ffmpeg && rm -rf /var/lib/apt/lists/*
COPY pom.xml .
RUN mvn dependency:go-offline -B
COPY src ./src
RUN mvn -B -Dtest=GameSceneDirectorTest,AwardVoicesTest,GameNeuroTimingTest,NeuroGameRulesTest,RewardRulesTest,NeuroGamePresetTest,NeuroWanNativeContractTest,VoiceModelsRegistryTest,BogdanVoiceControllerTest,NeuroKeyboardRapDemoTest,NeuroWanVideoProviderTest,NeuroScenePlanTest,NeuroReplacementPilotServiceTest,NeuroReplacementPipelineSimulationTest,NeuroPaidKlingReadTest,NeuroUploadResumeTest,GlobalExceptionHandlerTest,TestRoomBotReplacementTest,ReleaseTestBotSeatUseCaseTest,TestBotInitialRoomSetupTest,LiveAvatarSocketHandlerTest,AiVoiceSeatPolicyTest,AiVoiceSeatServiceTest,AiVoiceScriptedPartnerTest,AiVoiceDuoRoleTest,MatchPresenceExpectedRosterTest,AiVoiceDispatchSchedulerTest,AiVoiceSmallTalkServiceTest,AiVoiceGreetingTest,AiVoiceWordMemoryServiceTest,AiVoiceSkipCommandTest,PrepareYoutubeMemeClipUseCaseTest,PrivateYoutubeClipSourceTest,YoutubeMemeClipTest,YoutubeMemeSearchControllerTest,HighlightDeviceTest test
RUN mvn clean package -DskipTests

FROM node:22-bookworm-slim AS youtube_node

FROM eclipse-temurin:21-jre
# The extractor and FFmpeg run on HOT-HAT's server; players install nothing.
RUN apt-get update && apt-get install -y --no-install-recommends ffmpeg fonts-dejavu-core python3 python3-venv \
    && python3 -m venv /opt/yt-dlp \
    && /opt/yt-dlp/bin/pip install --no-cache-dir "yt-dlp[default]==2026.12.12" \
    && rm -rf /var/lib/apt/lists/*
# Speech recognition is local, never upload the voice to a new service.
RUN /opt/yt-dlp/bin/pip install --no-cache-dir vosk==0.3.45 && \
    /opt/yt-dlp/bin/python -c "import urllib.request, zipfile; urllib.request.urlretrieve('https://alphacephei.com/vosk/models/vosk-model-small-ru-0.22.zip','/tmp/ru.zip'); zipfile.ZipFile('/tmp/ru.zip').extractall('/opt/hh')" && \
    rm /tmp/ru.zip && /opt/yt-dlp/bin/python -c "import vosk; vosk.Model('/opt/hh/vosk-model-small-ru-0.22')"
RUN apt-get update && apt-get install -y --no-install-recommends libgl1 libglib2.0-0 libportaudio2 && rm -rf /var/lib/apt/lists/* \
    && /opt/yt-dlp/bin/pip install --no-cache-dir mediapipe==0.10.32 \
    && /opt/yt-dlp/bin/python -c "import urllib.request; urllib.request.urlretrieve('https://storage.googleapis.com/mediapipe-models/face_landmarker/face_landmarker/float16/1/face_landmarker.task','/opt/hh/face.task')"
COPY tools/quiet.py /opt/hh/quiet.py
RUN ffmpeg -loglevel error -f lavfi -i color=black:s=480x270:d=1 -threads 1 -y /tmp/black.mp4 && /opt/yt-dlp/bin/python /opt/hh/quiet.py /tmp/black.mp4 0.2 0.6 && rm /tmp/black.mp4
COPY tools/line.py /opt/hh/line.py
# The Debian apt nodejs is often Node 18, unsupported by yt-dlp's EJS solver.
# Include both supported Node 22 and yt-dlp-ejs from its default extras;
# fail the image build instead of silently deploying a broken extractor.
COPY --from=youtube_node /usr/local/bin/node /usr/local/bin/node
RUN node -e 'if(Number(process.versions.node.split(".")[0]) < 22) process.exit(1)' \
    && /opt/yt-dlp/bin/python -c "import importlib.metadata as m; print('yt-dlp',m.version('yt-dlp'),'yt-dlp-ejs',m.version('yt-dlp-ejs'))"
ENV PATH="/opt/yt-dlp/bin:$PATH"
WORKDIR /app
COPY --from=build /app/target/*.jar app.jar
EXPOSE 8092
ENTRYPOINT ["java", "-Xms128m", "-Xmx384m", "-XX:ActiveProcessorCount=2", "-XX:MaxMetaspaceSize=256m", "-XX:+ExitOnOutOfMemoryError", "-jar", "app.jar"]
