FROM python:3.11-slim
ENV PYTHONUNBUFFERED=1 PYTHONDONTWRITEBYTECODE=1 CUDA_VISIBLE_DEVICES="" OMP_NUM_THREADS=2 MKL_NUM_THREADS=2 OPENBLAS_NUM_THREADS=1 OMP_WAIT_POLICY=PASSIVE KMP_BLOCKTIME=1
RUN apt-get update && apt-get install -y --no-install-recommends git ca-certificates libsndfile1 libgomp1 libarchive-tools && rm -rf /var/lib/apt/lists/*
RUN pip install --no-cache-dir --index-url https://download.pytorch.org/whl/cpu torch==2.5.1 torchaudio==2.5.1
COPY agents/rvc-cpu/requirements.txt /tmp/requirements.txt
RUN pip install --no-cache-dir -r /tmp/requirements.txt
RUN git init /opt/rvc && git -C /opt/rvc remote add origin https://github.com/RVC-Project/Retrieval-based-Voice-Conversion-WebUI.git && git -C /opt/rvc fetch --depth 1 origin 81eed5e8f68b6bed1789f682fe78cdd324495afc && git -C /opt/rvc checkout --detach FETCH_HEAD && rm -rf /opt/rvc/.git
WORKDIR /opt/rvc
RUN python -c "from huggingface_hub import snapshot_download; snapshot_download('lj1995/VoiceConversionWebUI',allow_patterns=['hubert_base/*'],local_dir='assets')"
ENV HF_HUB_OFFLINE=1 PYTHONPATH=/opt/rvc:/app
COPY agents/rvc-cpu/ /app/
RUN python -m compileall -q /app && python -m unittest discover -s /app -p 'test_*.py' -q
CMD ["python","/app/server.py"]
