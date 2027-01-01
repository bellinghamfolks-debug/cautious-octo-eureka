# تجربة المستخدم الكفيف الآلي · The live trial

`app/src/trial` runs the app's own reading, describing and companion code against the real Gemini Live service, on a
server, with a user who only hears: pictures are held in front of it, questions are spoken to it, and what would have
reached the ear is recorded in real time, with every gap and everything thrown away unheard.

It is compiled only with `-PfieldTrial` and is never part of the app or of CI.

## Running it

```bash
VB_TRIAL=<folder> VB_RUN=<name> VB_MINUTES=5 VB_LIMIT=0.30 GEMINI_TEST_KEY=… \
  ./gradlew -PfieldTrial testDebugUnitTest --tests '*BlindUserTrial.reading'
```

- `<folder>/trial.json` holds the scenes (`reading`, `describing`, `companion`), the print boxes of each picture and the
  questions; `VB_SCRIPT` names another script. `voices` makes the questions' sound once.
- `VB_LIMIT` is in dollars per test; answers that were cut are counted at an assumed price, on the high side.
- `VB_PREVIOUS=1` uses the previous models, `VB_FAKE=1` a pretend service at no cost, `VB_PART=1/3` a third of the script,
  `VB_ONCE=1` one pass, `VB_DUMP=<dir>` keeps the requests word for word.
- The machine has to allow WebSocket connections; Claude's cloud container does not.

## Rules

- Pictures of people and recordings of the user never go into a script, and no field picture is ever committed.
- Keep a second script of pictures nothing was tuned on, and judge a change by that one.
- Listen to the sound. The transcript was complete in answers whose sound had stopped after one word.
