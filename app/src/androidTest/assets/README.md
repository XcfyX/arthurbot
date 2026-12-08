# Native perception photograph fixtures

These assets are packaged only in the instrumentation APK. No fixture is live-human/camera acceptance or evidence of physical movement.

| Asset | Official download | Bytes | SHA256 |
|---|---|---|---|
| `mediapipe-male-full-height.jpg` | https://storage.googleapis.com/mediapipe-assets/male_full_height_hands.jpg | 55,658 | `8a7fe5be8b90d6078b09913ca28f7e5d342f8d3cde856ab4e3327d2970b887f8` |
| `mediapipe-pose.jpg` | https://storage.googleapis.com/mediapipe-assets/pose.jpg | 44,100 | `c8a830ed683c0276d713dd5aeda28f415f10cd6291972084a40d0d8b934ed62b` |

Provenance and upstream license evidence: Google's official MediaPipe vision testdata [BUILD](https://github.com/google-ai-edge/mediapipe/blob/master/mediapipe/tasks/testdata/vision/BUILD) lists both photographs and declares `licenses = ["notice"]` with the Apache 2.0 comment. The [official Java HolisticLandmarkerTest](https://github.com/google-ai-edge/mediapipe/blob/master/mediapipe/tasks/javatests/com/google/mediapipe/tasks/vision/holisticlandmarker/HolisticLandmarkerTest.java) uses `male_full_height_hands.jpg` (638×1000). `pose.jpg` is 1000×667. The upstream package's Apache 2.0 license declaration is the available photo-license evidence; a separate photographer attribution is not documented, and neither image is claimed to be from NASA or public domain. See the upstream [license](https://github.com/google-ai-edge/mediapipe/blob/master/LICENSE), also packaged by the main APK at `perception-APACHE-2.0.txt`.

The native test runs the **production** provider/model/threshold against both original photographs. It requires at least one actual `person` detection with confidence >=0.4 and logs each result and measured inference latency. It also runs actual inference on a blank frame and requires no person.

For the Attention/Face/loss/search assertions, the selected actual person's bounding box is translated in normalized coordinate space; no additional pixel inference or live tracking is claimed for those translated observations. Their source is explicitly `PHOTO_FIXTURE_DERIVED/...`. The test's camera-running flag and timestamp sequence are injected into an isolated WorldState. This separates native photo detection from deterministic downstream policy verification. Live camera orientation, mirroring and humans entering/moving/leaving remain separate acceptance tasks.

## Retained historical fixture

`nasa-astronaut.png`: NASA photograph of Eileen Collins, 512×512, from pinned scikit-image v0.25.2:
https://raw.githubusercontent.com/scikit-image/scikit-image/v0.25.2/skimage/data/astronaut.png

NASA provenance and public-domain/no-known-copyright statement:
https://scikit-image.org/docs/stable/api/skimage.data.html#skimage.data.astronaut

An earlier real Mi 9 test composed this torso photograph into half of a black image and returned no person. That failure is retained as evidence, not converted into a pass; the fixture repair changes the test input, not production confidence thresholds. The current native smoke uses original full-body official test photographs instead.
