# Blurred pictures from the glasses

What was measured before build 100, and what was kept. The field pictures are not in the repository.

## What the glasses send

- 1280 x 720. The mean second difference of 80 field pictures (1800 x 854) peaks at 639 and 360 cycles, half of each side.
- The eSight app draws it into a wider window: everything was stretched sideways by 18.6 %. The round lens it draws for the
  zoom measured 112 x 95 in the pictures sent, and is round after the correction.
- The rhythm of 2.67 pixels is the third harmonic of our own JPEG's 8-pixel blocks: it grows with compression in a test picture.
- Focus comes and goes. The same box, eight seconds apart, went from unreadable to sharp.

## The bench

36 moments of simulated video with known print (Arabic and English, five to seven lines): focus hunting, hand movement, a curved
bottle, a mirrored lamp, weak light, H.264 at 900 kbit/s. Half of them were kept aside until the choice was made. Scored with
the app's own PP-OCR models, then a part of them with Gemini Live.

| What is sent | letters wrong, first half | letters wrong, kept aside |
| --- | --- | --- |
| the frame in hand | 52 % | 65 % |
| the sharpest frame, as the app chooses it | 39 % | 40 % |
| the best that choosing could do | 38 % | 39 % |

Gemini Live, 12 of those moments (in nine a sharper frame was there): numbers 24/70 from the frame in hand, 63/70 from the chosen
one; words 62/158 and 133/158. Wrong long numbers said: 17 and 13. Invention is less, not gone.

## Tried and not kept

| Idea | Result (letters wrong, unless said) |
| --- | --- |
| mean of all frames (build 99) | 29 % and 33 %, sharpest single frame 27 % and 29 % |
| mean weighed by sharpness, moved tile by tile, in the app | 48 % and 44 %, sharpest single 39 % and 39 % |
| best frame for each line by itself | as good as one frame for all lines |
| leaving mirrored light out of the mean | no gain |
| colour channel with the most contrast, mix of channels | 28 to 29 %, as it is 27 % |
| stretched contrast, CLAHE, sharpening | 28 to 29 % |
| Wiener, Richardson-Lucy | 26 to 31 % |
| enlarging by bicubic or Lanczos before sending | no difference |
| JPEG 90, 95, 4:4:4 against 84 and 72 | no difference; enlarged print goes at 84 |
| edge width against letter height as "can it be read" | called an unreadable field picture good |

## Kept

- The reader's certainty as the judge (0.985 by rank; best measure of blur 0.94). On the field pictures: 0.57 for the soft box,
  0.92 for the sharp one, 0.33 for the unreadable bottle, over 0.9 for clear pages.
- Waiting for a better frame only when that certainty is low.
- A number read alike in the two sharpest frames counts as sure: 75 of 192 numbers, none wrong; by certainty alone 34.
- Advice by cause: come closer, hold still, or tilt it.

- A page being read from a picture the phone was not sure of gives way, within its first four seconds, to the clear one.

## On real phones

Xiaomi 14 and Galaxy A36 in Firebase Test Lab, drawn labels with noise, the live service. Print in focus was read to the last
digit in every run (11 of 11 facts). The reader's look takes 50 to 200 ms on the Xiaomi and 90 to 370 ms on the Galaxy, while
the picture is encoded. The blurred scene found three faults that no simulation had shown: the wait was over before it began,
a wrong answer was spoken to its end although the picture had cleared, and two quick requests were owed two closings.

Not known: what the glasses' own zoom adds, the real frame and bit rate, and all of this on the user's own glasses.
