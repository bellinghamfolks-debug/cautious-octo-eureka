# Everything on the phone: what was measured

Build 103. All of it on a workstation with the app's own code; speed on a phone is not measured here.

**Pictures with known print:** 15 labels, signs, receipts and pages drawn for the purpose (315 words, 66 numbers), 22 pictures
of a field test with the glasses (1,577 words, most of them too small or blurred for anyone), 72 frames of simulated video.
The pictures of the field are not in this repository.

## Reading

Words read right of those printed, as they would be spoken (after the rule that decides what is certain enough).

| | drawn (315) | numbers right / wrong | field (1,577) | words not there, field |
|---|---|---|---|---|
| build 102 | 147 | 33 / 0 | 184 | 77 |
| lines no longer turned over by mistake | | | 217 | 71 |
| PP-OCRv6 detector, 1600 | 235 | 38 / 2 | 230 | 47 |
| unclip 1.12, strewn letters kept back | 264 | 43 / 1 | 265 | 36 |
| with Gemma 4 E2B and the witness | 290 | 63 / 1 | 252 | 48 |
| with Gemma 4 E4B and the witness | 302 | 64 / 0 | 302 | 25 |
| the same, the better small reader as witness | 302 | 64 / 0 | 427 | 72 |
| after the consultation: numbers put back, every figure witnessed | 298 | 62 / 0, 3 called unclear | 404 | 61 |
| for comparison, that small reader alone | 278 | 58 / 0 | 265 | 33 |

Build 102 also read a page out only when the mean of all its lines was .9: of the 22 field pictures it was silent on 10 to 13.

Tried and left out: PP-OCRv6 recognition (no Arabic in its alphabet; English no better), the tiny v6 detector (68 words of a hundred against 75),
PaddleOCR-VL 1.5 (did not finish one picture in a minute and a half on this machine beside another job), telling the model what is written in front of the user when it
writes down his question (it copied the print into the question).

## Numbers, after a second opinion on build 103

The Arabic recognizer leaves figures out of an Arabic line without a word: of "كبسة دجاج 32" it read "كبسة دجاج" at .96, of a menu it lost every
price. Both recognizers go over the line in the same steps, so a figure the English one reads where the Arabic one is silent is put back
(`LostNumbers`). Numbers read right by the small reader alone: 44 of 66 before, 61 after; in blurred video 116 of 396 before, 165 after.

A figure is spoken only if both readers read it; otherwise "رقم غير واضح" is said in its place. Sixteen right figures of the 88 the large reader gave were not seen by
the small one, and four wrong ones. Refusing to speak such a line at all would have cost the line too.

A list of names and figures is told row by row by where things stand on the paper (`PrintTable.rows`, `ListTelling`): the language model read a packet
as "fat 187", which was the calories. Questions about tables, real model, drawn tables: refrigerator 213 and freezer 77, the two changed about, one heading
covered, doses, prices: 12 of 12 right or rightly left open. On the field picture of an energy label, whose headings cannot be read, it gave the freezer's figure as the refrigerator's; now it says
"أرى 77 و213، ولا أستطيع تحديد أيها المقصود" (`PrintTable.unbound`, in code, not in the prompt).

## Describing and answering

Gemma 4 E4B described ten field views that had not been used before in correct Arabic. Wrong in them: the user's feet were a hand until it was told
that his own body shows at the bottom of the view; "there are no clear obstacles", which is now never spoken. Spoken questions (recorded, Saudi dialect): ten of
eleven written down right, "كم سعة الثلاجة" as "كم ساعة تلاجه". Asked whether an unreadable bottle was shampoo, both sizes said yes until they were
given the exact print and told not to go by the question.
