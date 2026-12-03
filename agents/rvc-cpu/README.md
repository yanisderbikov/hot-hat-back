# SCRUM-71 CPU RVC worker

Private CPU-only voice conversion for the explicitly labeled fictional parody game character. The trained model is not committed to Git. The exact private GitHub Actions artifact is stored under a content-addressed private S3 key and verified before extraction. No source recording is included in the model archive.

The temporary bootstrap endpoints require a signed GitHub Actions OIDC JWT from the exact private repository, branch and transfer workflow. Set RVC_BOOTSTRAP_ENABLED=false and remove the temporary public domain after the archive has been transferred and verified. The convert endpoint requires a separate internal bearer credential. No public model download endpoint exists.

The worker handles 800 ms mono PCM16 blocks at 16/24/32/40/48 kHz with 240 ms context and 50 ms algorithmic delay; state is per stream, bounded in memory and expires. It refuses parallel inference instead of accumulating a queue. No microphone audio or output is persisted. Run one replica with 2 CPU and 3 GB memory, then measure actual Railway latency before enabling the bot. Existing bots remain on their prior audio path.
