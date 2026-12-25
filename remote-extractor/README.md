# HOT-HAT private clip source
Runs as a separate Railway service outside the main game's region.
It only accepts POST /clip with X-Hot-Hat-Clip-Token, validates a YouTube video ID and startSeconds, and returns a temporary 10-second MP4 without storing user data.
GET /health does not expose MP4 or authentication state.
Set HOT_HAT_CLIP_SOURCE_TOKEN and HOT_HAT_CLIP_SOURCE_SMOKE_ID via Railway env; do not put credentials in Git.
The authoritative code is mirrored into backend new-dev, and the private Railway extractor is deployed from that branch. The game still requires real MP4 smoke verification.


Age verified session option: [AGE_AUTH.md](AGE_AUTH.md) (disabled unless explicitly configured).

## Preview timing

The image enables the two resident workers with HOT_HAT_CLIP_RESIDENT=1.
Each worker keeps at most one selected public VOD format for 120 seconds
in its process only. No account headers, cookie jar or private media leave
the service. Age-limited and unlisted sources require a fresh resolution for
each new window. An access denial is final. Set HOT_HAT_CLIP_RESIDENT=0 to
use the command-line extractor per window.

At boot the configured monitor ID primes the static player cache without
downloading a sample clip. The pinned library's optional player cache is
limited to two versions on ephemeral storage. HOT_HAT_PLAYER_CACHE=0 turns
off both initialization and this cache. CLIP_PLAYER_READY measures startup.
CLIP_SOURCE_TIMING measures the first MP4 after initialization, a local seek
and a distant seek on the authorized monitor sample while idle. These times
exclude transfer to the Java service and to the browser.
