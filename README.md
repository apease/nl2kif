# English → SUO-KIF translator

This program translates restricted English into SUO-KIF formulas that use SUMO terms. It does the reverse of SigmaKEE's English generation. It reads the `format` and `termFormat` statements, and the type statements (`instance`, `subclass`, `subAttribute`, `subrelation`, `domain`, `domainSubclass`, `range`, `rangeSubclass`), from the SUMO `.kif` files at https://github.com/ontologyportal/sumo. It also loads the WordNet 3.0 to SUMO mappings from that repository's `WordNetMappings` directory, giving word senses for nouns, verbs, adjectives and adverbs. It turns all of this into a state transition grammar and parses sentences against that grammar.

```
My wheel is on a table.
  => (exists (?T) (and (instance ?T Table) (orientation MyWheel ?T On)))
If my wheel is on my car then I want my car.
  => (=> (orientation MyWheel MyCar On) (exists (?I) (and (instance ?I Human) (wants ?I MyCar))))
My wheel is on my car and a book is on a table.
  => (exists (?B ?T) (and (instance ?B Book) (instance ?T Table) (orientation MyWheel MyCar On) (orientation ?B ?T On)))
A book is near there.
  => (exists (?B ?THERE) (and (instance ?B Book) (instance ?THERE Object) (orientation ?B ?THERE Near)))
I want a book or you want my car.
  => (or (exists (?I ?B) (and (instance ?I Human) (instance ?B Book) (wants ?I ?B)))
         (exists (?YOU) (and (instance ?YOU Human) (wants ?YOU MyCar))))
I don't want a book.
  => (exists (?I) (and (instance ?I Human) (not (exists (?B) (and (instance ?B Book) (wants ?I ?B))))))
If a book is on a table then I want the book.
  => (=> (and (instance ?B Book) (instance ?T Table) (orientation ?B ?T On))
         (exists (?I) (and (instance ?I Human) (wants ?I ?B))))
All primates are mammals.
  => (subclass Primate Mammal)
Some man owns a car.
  => (exists (?M ?C) (and (instance ?M Man) (instance ?C Automobile) (possesses ?M ?C)))
Every man owns a car.
  => (=> (instance ?M Man) (exists (?C) (and (instance ?C Automobile) (possesses ?M ?C))))
A few men own a car.
  => (exists (?G) (and (instance ?G Collection) (greaterThan (CardinalityFn ?G) 1)
       (forall (?M) (=> (member ?M ?G) (and (instance ?M Man)
         (exists (?C) (and (instance ?C Automobile) (possesses ?M ?C))))))))
Some man walks to a store.
  => (exists (?M ?S ?W) (and (instance ?M Man) (instance ?S Store) (instance ?W Walking)
       (agent ?W ?M) (destination ?W ?S)))
I don't walk quickly.
  => (exists (?I) (and (instance ?I Human)
       (not (exists (?W) (and (instance ?W Walking) (agent ?W ?I) (manner ?W Quick))))))
The ice melts.
  => (exists (?I ?M) (and (instance ?I Ice) (instance ?M Melting) (patient ?M ?I)))
A red car is on a table.
  => (exists (?C ?T) (and (instance ?C Automobile) (instance ?T Table) (attribute ?C Red) (orientation ?C ?T On)))
Einstein is a physicist.
  => (attribute Einstein Physicist)
A house employs a man.
  => (exists (?H ?M) (and (instance ?H Group) (instance ?M Man) (employs ?H ?M)))
```

## Quick start: start.sh

```
./start.sh                          # set up whatever is missing, then translate at a "> " prompt
./start.sh -- --tense now -n 3      # options after -- go to the translator
./start.sh --no-llm --no-sigma      # just the translator
./start.sh --setup-only             # set up, print the translate command, and exit
```

`start.sh` does, in order:
1. **Tools:** checks for git, curl and a JDK 17 or later. If the JDK is missing, it offers to install OpenJDK 21 with apt, dnf or Homebrew, asking first because that needs sudo.
2. **Compile:** compiles NL2KIF when a source file is newer than the last build.
3. **Grammar:** builds `sumo.grammar` if it's missing, cloning SUMO into `~/.nl2kif/sumo` if there's no checkout (`SUMO_DIR`).
4. **Ollama:** starts the Ollama server if it isn't running and pulls the model (`--model`, default `llama3.1:8b`). If Ollama isn't installed, it offers to install it with Ollama's official installer, asking first.
5. **sigma-rs:** installs sigma-rs into `~/.sigmakee` with its official installer if no sigma-rs `sumo` is found. It tells sigma-rs's `sumo` apart from Eclipse SUMO's program of the same name. Then it loads the SUMO checkout into `~/.nl2kif/sigma/SUMO.lmdb`, reloading only when the checkout changes, and checks that validation works.
6. **Translate:** starts `translate` with `--llm` and `--validate` for whichever helpers are working, and the rejection log in `~/.nl2kif/logs/`.

What it fetches:
- Things that need no administrator rights (SUMO, the model, sigma-rs) are fetched without asking.
- The JDK and Ollama need sudo, so it asks first. `--yes` answers yes for you.

When something fails:
- It says what failed, shows the end of that step's log from `~/.nl2kif/logs/`, and suggests a fix.
- NL2KIF then starts without that helper. With `--require-all` it stops instead.
- An Ollama server the script started is stopped when the translator exits (`--keep-ollama` leaves it running).

`--check-consistency` adds the prover check. `--rebuild` recompiles and rebuilds the grammar. `./start.sh --help` lists every option and environment variable.

## Updating from a downloaded zip: update.sh

```
./update.sh                 # the newest ~/Downloads/nl2kif*.zip -> ~/workspace/nl2kif, build, commit, push
./update.sh -n              # show what would change
./update.sh --no-push       # commit, but don't push
./update.sh -C DIR ZIP      # another clone, another zip
./update.sh --test          # also run the regression tests before committing
```

1. **Up to date first:** `git pull --ff-only` brings the clone up to date with GitHub.
2. **Copy:** the zip's files are copied over the clone. The clone's `.git`, `build/`, generated files, and files the zip doesn't have are kept. If you have uncommitted changes to a file the zip would replace, it stops (`--force` overwrites them).
3. **Build:** `./build.sh` compiles the new code. If the build fails, nothing is committed or pushed, and `start.sh` keeps working from the last good build until it is fixed.
4. **Commit and push:** exactly the zip's files are staged, so your own untracked files (such as `.kif` output) are not committed. The commit message names the version, and the branch is pushed.

## The knowledge base: the same .kif files for NL2KIF and sigma-rs

NL2KIF's grammar and sigma-rs always load the same `.kif` files:
- **SUMO:** the files at the top level of the checkout, except the `tiny*.kif` test subsets.
- **SUMO's `development/` folder,** with `--development` (off by default).
- **This project's files:** `data/extra-formats.kif`, `extra-terms.kif`, `tense.kif` and `example.kif`.

How they are kept the same:
- **The grammar records its files.** It lists the files it was built from, with their checksums (`KBFILE` rows in the grammar file).
- **sigma-rs's database gets a stamp.** A file next to the database, `SUMO.lmdb.loaded-from`, lists the SUMO files loaded into it.
- **Every start compares the two.** When translate, chat or status starts with sigma-rs, the lists are compared. If they differ (the grammar was rebuilt, SUMO changed, or `--development` was switched), sigma-rs's database is loaded again from the grammar's files first. The project's files are given to sigma-rs with `-f` on every call. If the database cannot be made to match, the command stops rather than run with a different knowledge base.
- **A stale grammar is rebuilt.** `build.sh` and `start.sh` rebuild the grammar when its files changed on disk (a `git pull` in SUMO, say). The command `java -cp build englishtokif.Main kb-check GRAMMAR [--development]` reports what changed, and `... sync-sigma GRAMMAR --sigma BIN --sigma-db DB` brings sigma-rs in step by hand.

```
./start.sh --development          # SUMO's development/ files too: sumo-dev.grammar and SUMO-dev.lmdb
./build.sh --development          # build (or bring up to date) sumo-dev.grammar
./wiki2kif.sh --development URL   # translate a page with it
```

Each set of files has its own grammar (`sumo.grammar`, `sumo-dev.grammar`) and its own sigma-rs database (`~/.nl2kif/sigma/SUMO.lmdb`, `SUMO-dev.lmdb`), so switching between them doesn't reload anything. SUMO's `development/` files are works in progress: they define more terms (63 of the terms WordNet maps to are defined only there), but may contain errors. The `.kif` files that `wiki2kif.sh` writes say which set was used.

## Building: build.sh

```
./build.sh                    # compile into build/ when the sources changed
./build.sh --grammar          # also rebuild sumo.grammar (from $SUMO_DIR, ~/.nl2kif/sumo or ../sumo)
./build.sh --sumo ~/sumo      # the same, from a given SUMO checkout
./build.sh --jar              # also make nl2kif.jar: java -jar nl2kif.jar translate sumo.grammar
./build.sh --test             # also run tests/nl2kif-tests.txt -> status.html (toy provers answer the questions)
./build.sh --selftest         # also run the template round trips -> selftest.html
./build.sh --clean --force    # start from nothing
```

The build is current when `build/.compiled` holds the checksum of the sources, rather than when the sources are older than the build: `unzip` keeps an archive's old file times. `start.sh` and `wiki2kif.sh` use the same stamp, so after `./build.sh` they don't compile again. The grammar is also built when `sumo.grammar` is missing and a SUMO checkout can be found. Give Java more memory with `JAVA_OPTS=-Xmx4g` if needed.

## Build and run (Java 17+)

```
javac -d build src/englishtokif/*.java

# compile every top-level .kif file of a SUMO checkout and its WordNetMappings directory,
# plus this project's extra wordings and example names
git clone --depth 1 https://github.com/ontologyportal/sumo
java -cp build englishtokif.Main build sumo.grammar sumo data/extra-formats.kif data/extra-terms.kif data/tense.kif data/example.kif

# translate (arguments, or one sentence per line on stdin)
java -cp build englishtokif.Main translate sumo.grammar -n 3 "My wheel is on a table."

java -cp build englishtokif.Main selftest sumo.grammar   # English from every template, parsed back
java -cp build englishtokif.Main dump sumo.grammar       # print the state graph
```

Options for `translate`:
- `-n N` shows the N best readings.
- `--tense ignore` (the default): no tense. Explicit dates ("in 2024") are still kept.
- `--tense now`: tense relative to the constant `Now`.
- `--tense clock`: tense relative to the current minute, `?NOW`, an instance of `(MinuteFn 23 (HourFn 16 (DayFn 25 (MonthFn November (YearFn 2026)))))`. `--now 2026-11-25T16:23` fixes the time; otherwise this computer's clock is used.
- `-t FILE` adds more KIF (terms, templates, taxonomy) without rebuilding the grammar, for example `-t Mid-level-ontology.kif`.
- `--strict` rejects words that are not known terms.
- `--process-types FILE` restricts event clauses to a ProcessTypes spreadsheet (CSV). Without it, `data/ProcessTypes.csv` is used if it exists (in the working directory or next to the grammar file). `--process-types none` turns the restriction off. See "Case roles from the ProcessTypes spreadsheet" below.
- `--log FILE` is where the translator explains, sentence by sentence, which interpretations the spreadsheet ruled out and why (default `translation.log`).

### Progress and verbosity

Anything that takes more than about a second shows a spinner with the elapsed time on the terminal: loading the grammar, translating, sigma-rs checks, the prover, the LLM, running tests, building the grammar. When output goes to a file or a pipe, a long operation is reported once as a line instead. `NL2KIF_NO_SPINNER=1` turns the spinner off.

`--verbosity N` (or `-v`, `-vv`, `-vvv`), on any command and on `start.sh`, adds detail:

| Level | NL2KIF | start.sh |
|---|---|---|
| 0 (default) | the usual messages, and spinners | the steps, with spinners |
| 1 | how long each step took; each LLM rewrite; the prover's verdict | tool versions, paths, how long each step took |
| 2 | the sigma-rs commands run; the readings found, with scores; ProcessTypes rejections; failing tests in `status` | the commands run, with their output as it happens |
| 3 | everything sent to and received from sigma-rs and the LLM; every reading | also traces the script itself (`set -x`); passes `--verbosity 3` on to NL2KIF |

`start.sh` passes its level on to NL2KIF. Background contradiction checks in chat mode never draw a spinner; at level 2 they are logged as "(background)".

### Modality: can, may, must, should, rights and obligations

Statements (and, in chat mode, questions) with modal verbs or deontic wording are built around the plain translation F of the inner clause:

| English | SUO-KIF |
|---|---|
| John can drive. (an agent; an action with no object) | `(capability Driving agent John)` |
| John cannot swim. | `(not (capability Swimming agent John))` |
| John can drive a car. / A rock may fall. | `(modalAttribute F Possibility)` |
| must/should with a subject that is not an agent | `(modalAttribute F Obligation)` |
| John must pay. / John should not smoke. | `(holdsObligation John F)` / `(holdsObligation John (not F))` |
| John is allowed (permitted, authorized) to drive. | `(holdsRight John F)` |
| John is required (obliged) to pay. | `(holdsObligation John F)` |
| John is forbidden (prohibited) to smoke. | `(holdsObligation John (not F))` |
| Mary allows (permits, lets) John to drive. | `(confersRight Mary John F)` |
| Mary requires (obliges, orders) John to pay. | `(confersObligation Mary John F)` |
| The government forbids John to smoke / from smoking. | `(confersObligation ?G John (not F))` |

- SUMO's alethic attribute is `Possibility`; there is no `Possible`.
- Argument orders follow SUMO's own signatures: `(holdsRight AGENT FORMULA)`, `(confersRight GRANTOR AGENT FORMULA)`, `(capability PROCESS-CLASS ROLE OBJECT)`.
- The agent's role in `capability` is the one the event clause (and the ProcessTypes sheet) gives the subject.
- When a SUMO template contains the modal word as part of a longer phrase ("%1 may have %2") and reads the sentence with fitting argument types, the template's reading is used instead.

### Times, event order, the passive and the weather

| English | SUO-KIF |
|---|---|
| John kicked the ball on Tuesday. | `(instance ?T Tuesday) ... (during (WhenFn ?K) ?T)` |
| Mary graduated on May 5, 2012. | `(instance ?D (DayFn 5 (MonthFn May (YearFn 2012)))) ... (during (WhenFn ?G) ?D)` |
| ... at 3:50pm Tuesday / at 3:50pm on Tuesday | `(instance ?D (MinuteFn 50 (HourFn 15 Tuesday)))` |
| ... Saturday night (morning, afternoon, evening) | `(instance ?D Saturday) ... (holdsDuring (EveningFn ?D) ...)`; SUMO has no NightFn |
| Bill was fired after he robbed the bank. | both events, `(earlier (WhenFn ?R) (WhenFn ?F))`; "before" the other way; "while": `overlapsTemporally` |
| Bill was fired. / The ball was kicked by John. | the passive, read as the active: `(patient ?F ?B)` |
| It's cold today. | `(holdsDuring Now (attribute ?HERE ColdTemperature))`, or `(holdsDuring Now (attribute ?I FeelingCold))` |
| John was equidistant from A and B. | `(distance J A (MeasureFn ?N1 ?U)) (distance J B (MeasureFn ?N2 ?U)) (equal ?N1 ?N2)` |
| Mark was asleep at the wheel. | `(instance ?DR Driving) (agent ?DR ?M) (attribute ?M Asleep)` |

Notes:
- **Times:** a time is now just an instance of its own class, `(instance ?T Tuesday)`, without an extra `(instance ?T TimeInterval)`. A bare weekday works without "on".
- **"after" / "before":** a pronoun in one clause refers to the other clause's subject ("he" → Bill), and the same named person in both clauses is one individual.
- **The passive:** it is skipped when a SUMO template itself contains the participle ("is located").
- **Verb meanings:** a process class named after the verb is preferred to broader WordNet mappings: graduate → Graduation, kick → Kicking, fall → Falling, pay → Payment.
- **ProcessTypes:**
  - Kicking's object is `objectTransferred`.
  - Robbing's object is its `victim`.
  - Graduation has rows for a person graduating.

### Wanting, liking, causing and preventing

| English | SUO-KIF |
|---|---|
| John wants eggs. / John likes eggs. (a kind of thing) | `(wants John BirdEgg)` |
| John wants a car. | `(exists (?C) (and (instance ?C Automobile) (wants John ?C)))` |
| John wants to eat eggs with bacon. | `(desires John (exists (?EGG ?B ?E) (and (instance ?EGG BirdEgg) (instance ?B Bacon) (instance ?E Eating) (agent ?E John) (patient ?E ?EGG) (patient ?E ?B))))` |
| John likes to eat eggs. / John likes eating eggs. | `(desires John (exists (?EGG ?E) (and ... (patient ?E ?EGG))))` |
| John is obliged / forbidden to eat eggs. | `(holdsObligation John F)` / `(holdsObligation John (not F))` |
| The government inhibits smoking. | `(inhibits ?G Smoking)` |
| The government prohibits smoking. | `(prohibits ?G (exists (?S) (instance ?S Smoking)))` |
| The rain hindered driving. | `(hinders ?R Driving)`; with a kind as subject, `hindersSubclass` |
| The vaccination prevented an infection. | `(prevents ?V InfectiousDisease)` |
| Vaccination prevents disease. | `(preventsSubclass Vaccination DiseaseOrSyndrome)` |
| The fire caused the explosion. | `(causes ?F ?E)`; with kinds on both sides, `causesSubclass` |
| John is hungry because John did not eat. / Because S2, S1. | `(causesProposition F2 F1)` |

When either side of "cause" is more than a simple process noun, the sentence is analysed side by side:

| English | SUO-KIF |
|---|---|
| High blood pressure causes strokes. (a condition) | `(causesProposition (attribute ?X HighBloodPressure) (exists (?S) (and (instance ?S Stroke) (experiencer ?S ?X))))` |
| The broken pipe caused water damage to the house. (a participle; a nominal event) | `(exists (...) (and (instance ?BR Breaking) (patient ?BR ?P) (instance ?D Damaging) (instrument ?D ?W) (patient ?D ?H) (causes ?BR ?D) ...))` |
| Heating the water while in Denver to 203°F degrees caused it to boil. (a gerund clause; "it") | `(exists (?W ?H ?B) (and (instance ?H Heating) (patient ?H ?W) (eventLocated ?H DenverColorado) (holdsDuring (EndFn (WhenFn ?H)) (measure ?W (MeasureFn 203 FahrenheitDegree))) (instance ?B Boiling) (patient ?B ?W) (causes ?H ?B)))` |

The cause can be:
- **A condition:** an attribute such as a disease. It becomes a formula about a free variable, and the caused process happens to the same individual (as experiencer for pathologic and psychological processes, otherwise as patient).
- **A gerund clause:** "Heating the water", optionally with "(while) in PLACE" and "to N°F/°C/K".
- **A thing:** a participle before the noun ("broken") makes the cause that process (a Breaking with the pipe as patient). Otherwise the cause is some process the thing is involved in (`involvedInEvent`).

The effect can be:
- **"NP to VP":** "it to boil". "it" is the thing the cause acted on.
- **A nominal event:** "water damage to the house". The head noun's process, modifier nouns as instruments, the "to/of/on" phrase as patient.
- **A kind of process:** for a condition, as above.

Notes:
- **Verbs:** want, like, love, desire, wish and enjoy (any tense) followed by "to VP" or "VPing" give `desires`. Followed by a noun phrase they give `wants`.
- **Bare nouns:** a bare plural or mass noun ("eggs") gives the class, as asked. SUMO declares `wants`'s second argument as `Physical`, an instance, so sigma-rs validation may flag `(wants John BirdEgg)`. "a car" gives an instance.
- **Instance or class:** the causal verbs use templates in `data/extra-formats.kif`. They give the relation between instances and the one between classes the same wording, and the argument types decide which applies.
- **Formula arguments:** a Formula argument filled by a kind of process becomes "some such process happens".
- **Class arguments:** a class argument filled by "an X" becomes the class X.
- **`causesFormula`:** SUMO has no `causesFormula` (checked against the current repository). `causesProposition`, its relation between two formulas, is used instead.
- **Event participants:** a participant in an event is always an instance. "eats eggs" is `(instance ?EGG BirdEgg) (patient ?E ?EGG)`, never `(patient ?E BirdEgg)`.
- **ProcessTypes rows added:** Eating rows for `BirdEgg` and `Egg` (SUMO doesn't make them `Food`), and for "with" + `Food` as a second patient ("eggs with bacon").

### Prepositions, causes, purposes, comparison and quantity

| English | SUO-KIF (abridged) |
|---|---|
| The boy is looking towards the beach. | "toward(s)" is always `destination` |
| He ran through the fields. | `(located ?R ?F)`: "through" with no destination or origin says where |
| He ran through the field to the house. | `(path ?R ?F) (destination ?R ?H)`: a second prepositional phrase is placed by the general rules |
| She told me about her friend. | `(destination ?T ?I) (refers ?T ?F) (friend ?F ?SHE)`: "about" is `refers` for communication and thought |
| The soldiers came with their girlfriends. | "with" a person in a motion: both are agents; "girlfriend" is a `Woman` who is a `friend` |
| He turned on the heater for Linda. | "for" a person: `benefits`, or `serviceRecipient` in a `ServiceProcess` |
| The government reacted with caution. | "with" an attribute: `manner` |
| He died because of the cold. | `(causesProposition (attribute ?HE FeelingCold) (experiencer ?D ?HE))`; also an attribute such as `ColdTemperature`, or a process that `causes` the event |
| He did it to save himself. | `(hasPurposeForAgent ?ACT ?HE (not (attribute ?HE Dead)))` in SUMO's argument order (thing, agent, formula). "did it" is some `Process`. save/rescue/kill/heal/cure give a resulting state; other verbs give the event as the formula. "allows John to drive" and other infinitive complements are not purposes |
| He only sees her at Christmas and Easter. | `(not (exists (...) (and SEEING (instance ?OCC1 ChristmasDay) (not (during (WhenFn ?S) ?OCC1)) ...)))` |
| XJ6 is a small asteroid. | `(instance XJ6 Asteroid)` and: one with an asteroid's `diameter` is likely larger. For heavenly bodies size is `diameter`, otherwise `measure` |
| Kim is very tall. | likely taller than a `FullyFormed` `Human` of the same sex (from FirstNames.csv, if the name is listed) |
| The Mars Pathfinder mission was expensive. | `MarsPathfinderMission` is an `OrganizationalProcess` whose `monetaryValue` is greater than others' |
| Kim is taller than Lee. | `(height Kim (MeasureFn ?N1 ?U)) (height Lee (MeasureFn ?N2 ?U)) (greaterThan ?N1 ?N2)`; bigger/smaller use SUMO's `larger` / `smaller` |
| Kim is six feet tall. | `(height Kim (MeasureFn 6 FootLength))`: digits or number words, and feet, inches, meters, pounds, kilograms, dollars, years |
| My coffee is neither cold nor hot. | `(not (attribute ?C ColdTemperature)) (not (attribute ?C HotTemperature))` |
| Felix bought too many onions. | the `Collection` bought, its `memberCount` and `memberType`, and someone `desires` that Felix had a smaller one |

Gradable adjectives: tall/short → `height`, long → `length`, wide/narrow → `width`, deep/shallow → `depth`, heavy/light → `weight`, expensive/costly/cheap → `monetaryValue`, old/young → `age`, big/large/small/little → `diameter` or `measure`.

`--named-individuals` (translate, and as a test option) makes a first name one constant (`Kim`) instead of a variable (`?KIM`), as chat mode does.

Notes on the suggested targets: SUMO has no `Adult` (`FullyFormed` is used), `SpaceMission`, `Caution`, `TurningOn` (`TurningOnDevice` is), or `MyCoffee`. `objectTransferred` needs a `Transfer`, which `Translocation` and `Buying` are not, so a sheet row's role that the process cannot have becomes `patient`. Unbound variables in the suggested targets (`?D`, `?BAG`) are left out. Not handled yet, and kept as failing tests: "From this window, the views are magnificent" and "He appeared on the news, speaking for the State Department". "their" is not yet resolved to the soldiers.

### Questions in translate mode

A question typed to `translate` is read as chat mode reads it, never simplified into a statement, and shown as its conjecture. With sigma-rs (`--validate`, as start.sh sets up), it is also answered from SUMO plus the statements translated earlier in the session. These are the statements you confirmed; a statement you weren't asked about counts too, but one you said was wrong doesn't. They are given to the prover for that question only, with `-f`, and nothing is committed to the database.

```
> Adam flew to Scotland last June.
  => (exists (?ADAM ?F ?T) (and ... (destination ?F Scotland) (during (WhenFn ?F) ?T)))
> Where did Adam fly?
  => (exists (?WHERE) (exists (?ADAM ?F) (and ... (destination ?F ?WHERE))))   [read as "Adam fly to ?WHERE"]
  answer: Scotland   (proved from SUMO and the 1 statement translated in this session; proof in the log)
> Who flew to Scotland?
  answer: someone named "Adam"
```

- **"Where":** read as a destination ("fly to ?WHERE"), and also as a location ("in"/"at ?WHERE"). The prover tries the readings in turn until one is proved, in chat mode too.
- **Unnamed answers:** an answer the statements describe without a constant (a named person is `?ADAM` with `(names "Adam" ?ADAM)`) is asked again for its name. With `--named-individuals`, Adam is the constant `Adam`.
- **The LLM simplifier** (`--llm`) is used for a question only if no reading of it is found. Its rewrite must still be a question with the same question word; a rewrite that turns the question into a statement is rejected and the model is asked again. The prompt in `data/simplify-prompt.txt` says the same.
- **Time phrases:** "last June" and "next Tuesday" are read as times. With `--tense clock` they are the actual month or day, (MonthFn June (YearFn 2026)). Otherwise they are the most recent June before `Now`, or the first Tuesday after it.
- **"When":** a when-question first asks for the time the event was `during` and that time's class: `(exists (?WHEN ?CLASS) (and ... (during (WhenFn ?F) ?WHEN) (instance ?WHEN ?CLASS)))`. "When did Adam fly?" is then answered "during June", or "during (MonthFn June (YearFn 2026))" with the clock. If that isn't proved, it falls back to `(equal ?WHEN (WhenFn ?F))`. With full SUMO the prover can bind ?CLASS to any class of that time, including a general one such as `TimeInterval`.

### Adjectives and adverbs

| English | SUO-KIF (abridged) |
|---|---|
| John throws the ball quickly. / John quickly throws the ball. | `(manner ?T Quick)` |
| John walks slowly. | `(manner ?W Slow)` |
| The car is green. / A green car ... | `(color ?C Green)` |
| The television is on. / The light is off. | `(deviceState ?T DeviceOn)`, `(deviceState ?L DeviceOff)` |
| Mary is happy. | `(attribute ?M Happiness)` |

- **Adverbs of manner** give `manner`, whether they follow the verb's clause or come just before the verb. An adverb before the verb is also read moved to the end of its own clause, before "and", "or", a comma or the full stop. If the sentence as written already reads without inventing terms ("crater completely fills leech", a template), that reading stays first.
- **An adverb's attribute** is the one named after its adjective (slowly → `Slow`, quickly → `Quick`), then the adjective's WordNet senses that are attributes. WordNet's own adverb mapping comes last; for "slowly" it is only the class `NormativeAttribute`.
- **Adjectives** give `attribute`, narrowed to the most specific subrelation of `attribute` that fits. That is the one whose own declared second-argument type has the value as an instance, and whose first argument admits the thing:
  - colors → `color` (`ColorAttribute`);
  - device states → `deviceState` (`DeviceStateAttribute`);
  - developmental forms → `developmentalForm`; and so on.

  With no such subrelation ("happy" is an emotional state), it stays `attribute`. Gradable adjectives in comparisons still use measures (see above).
- **Device states:** "X is on/off/open/closed" (and "switched on", "turned off") for a device gives `deviceState` with SUMO's `DeviceOn`, `DeviceOff`, `DeviceOpen` or `DeviceClosed`. SUMO's `On` is a position, as in "on the table".
- **Word preferences:** `data/word-preferences.csv` sets a word sense's prior (`PHRASE,SYMBOL,PRIOR`) whenever the grammar is loaded, with no rebuild. It makes "television" the `TelevisionSet` rather than WordNet's favourite, the `TelevisionReceiver` component.

### Everyone, someone, nobody

| English | SUO-KIF |
|---|---|
| Everyone eats ice cream. / Everybody ... | `(=> (instance ?H Human) (exists (?E ?I) (and (instance ?I IceCream) (instance ?E Eating) (agent ?E ?H) (patient ?E ?I))))` |
| Someone eats ice cream. / Somebody ... | `(exists (?H ?E ?I) (and (instance ?H Human) ...))` |
| Nobody walks. / No one walks. | `(not (exists (?H ?W) (and (instance ?H Human) (instance ?W Walking) (agent ?W ?H))))` |
| John sees everyone. | `... (forall (?H) (=> (instance ?H Human) ...))` |

everyone, everybody, someone, somebody, nobody and "no one" quantify over `Human`; everything, something and nothing quantify over `Object`. They are never read as names.

### Definitions, purposes, and no invented terms

| English | SUO-KIF |
|---|---|
| A saw is a tool. | `(subclass Saw HandTool)` |
| A saw is used to cut things. | `(=> (instance ?S Saw) (hasPurpose ?S (exists (?C) (and (instance ?C Cutting) (instrument ?C ?S)))))` |
| The saw is used to cut wood. | `(exists (?S) (and (instance ?S Saw) (hasPurpose ?S (exists (?W ?C) (and ... (instrument ?C ?S))))))` |
| A saw is a tool used to cut things. | no reading; the LLM simplifier splits it into the two sentences above |

- **Definitions of a kind:** "A/An X is a/an Y" with two class nouns gives `subclass`. There is none when Y is a role ("A man is a doctor": `attribute`), or when Y is narrower than X ("An animal is a dog").
- **"X is/are used to VP"** (or "used for VPing") makes X the `instrument` of the process, which is X's `hasPurpose`:
  - It applies only when X is an Object, since a process has no instrument.
  - `hasPurpose`'s first argument is Physical, an instance. So for a kind ("a saw", "saws") the statement is about each instance; for "the saw" or a name it is about that one.
  - A vague object ("things", "stuff") is dropped.
- **No reading with a term SUMO lacks:** whatever construction built a reading, it is dropped if any of its symbols is not one of these:
  - a SUMO term;
  - a term declared in this project's `data/*.kif`, such as `MyCar`, or `IceCream`, which SUMO defines only in its `development/` files (sigma-rs is given these files too);
  - a relation SUMO gives an English format for.

  A word WordNet maps to a term the loaded SUMO files don't define (166 of 58,283 mapped terms) gets no reading from that mapping.
  - a constant for a name that the reading explains with `(names "..." X)`.

  The terms rejected this way are reported with the sentence: in the `.kif` file, and to the LLM.
- **sigma-rs's verdict counts too.** With `--validate`, a reading sigma-rs rejects is not used: one with errors, or with a symbol it reports as unknown (other than names and the project's lexicon terms). The next reading it accepts is used, or the sentence gets no translation, with sigma-rs's reasons. With `--llm`, a rewrite whose reading sigma-rs rejects counts as a failure, so the LLM is asked again with sigma-rs's reasons.
- **Versions:** `java -cp build englishtokif.Main --version` prints this version of NL2KIF. `build.sh`, `wiki2kif.sh` and the header of every `.kif` file show it too, so an old build is easy to spot.
- **No invented terms from common nouns:** a new term is made only from a proper noun, every word capitalized ("Roaring Creek", "XJ6"). The sentence's first word counts only if the lexicon doesn't know it, so "Honey" in "Honey bees ..." doesn't. A sentence whose common nouns the grammar can't read now has no reading, instead of one with a term like `ToolUsed` or `SixLeg`. The LLM simplifier (`--llm`) then rewrites it. Its prompt shows how to split "X is a Y used to Z".

### Translating a Wikipedia page: wiki2kif.sh

```
./wiki2kif.sh https://simple.wikipedia.org/wiki/Honey_bee         # -> Honey_bee.kif
./wiki2kif.sh                                                      # asks for the URL
./wiki2kif.sh --no-llm --no-sigma URL                              # the grammar alone
./wiki2kif.sh --model qwen2.5:7b URL                               # another Ollama model
./wiki2kif.sh --json page.json                                     # a saved API answer, offline
```

**The LLM simplifier and sigma-rs are on by default.** The script first runs `./start.sh --setup-only`, which compiles NL2KIF, builds or updates the grammar, and does the following:
- **Ollama:** starts it if it isn't running, and downloads the model the first time. A server already running with the model is enough, even without the `ollama` program.
- **sigma-rs:** installs it if needed, and loads the grammar's `.kif` files into its knowledge base.

A sentence the grammar cannot read, or whose translation sigma-rs rejects, is then rewritten by the LLM and tried again. If Ollama or sigma-rs can't be set up, the page is translated without it, and the script says which is off and why. `--no-llm` and `--no-sigma` turn them off; the Ollama server is left running for the next page.

1. **Fetch:** the page's plain text comes from the MediaWiki API (`action=query&prop=extracts&explaintext`). curl and python3 are needed.
2. **Split:**
   - Section headings and short caption lines are skipped.
   - The text stops at the reference sections (References, Other websites, Related pages, ...); `--keep-going` keeps them.
   - Sentences are split with abbreviations ("Dr.", "U.S.") and initials ("J. R. Smith") protected.
3. **Clean:** each sentence loses its footnote marks ("[1]") and parenthetical asides ("(born 1950)"). The original sentence is kept for the file.
4. **Translate:** the sentences go to `nl2kif translate --kif-out FILE` with the LLM and sigma-rs (unless turned off), and with any options given after `--`.

**The .kif file** is named after the page's title (`Honey bee` → `Honey_bee.kif`) unless `-o` is given. Each sentence is a comment (`; sentence 3: ...`, with `; read as: ...` when it was cleaned), followed by:
- **its translation**, with notes when the LLM simplified it, when it invents new terms (a word the grammar doesn't know), or how many interpretations the ProcessTypes sheet rejected;
- **or comments saying why it has none:** words not in the lexicon, or no construction covering it, with the ProcessTypes rejections.

A translation that fails sigma-rs's checks, and a question's conjecture, are written as comments, so the file loads cleanly. The file ends with a count of sentences translated and not. The full log of each translation is in `~/.nl2kif/logs/wiki2kif-TITLE.log`.

`translate --kif-out FILE [--source TEXT]` can also be used directly. An input line `ORIGINAL<TAB>TEXT` translates TEXT and cites ORIGINAL. `tests/wiki-sample.json` is a short sample page in the API's format.

### Answers from Vampire: answer literals and Skolem constants

Questions in translate, chat and status are answered with Vampire's `--question_answering answer_literal`:

1. **sigma-rs writes the problem.** It writes the question as a TPTP problem (`sumo ask CONJECTURE -k FILE`), with SUMO and the session's statements.
2. **Vampire answers it.** nl2kif runs Vampire on that file with `--question_answering answer_literal`, plus `-t` and `--proof tptp`.
3. **The answer tuple is read.** Vampire's line `% SZS answers Tuple [[s__Scotland]|_] for ...` gives the values of the conjecture's outermost existential variables, in order. The newer form `[[X->s__Scotland]|_]` is read too. Values go back to SUMO names (`s__Scotland` is `Scotland`).
4. **Skolem answers are traced.** An answer that is a Skolem constant or function (`sK0`, `sK3(...)`) is something the statements say exists without naming it. nl2kif finds the proof step that introduced it: the `skolemisation` inference whose `new_symbols(skolem,[sK0])` names it. It then follows that step back to the input formula and finds the variable `sK0` replaced there (`?ADAM` of the statement).
   - **Its type** is the class in an `(instance sK0 C)` atom. Otherwise it is the most specific of SUMO's `domain` types for the argument positions `sK0` fills; for example, the second argument of `agent` is `AutonomousAgent`.
   - **Its name** comes from a `(names "Adam" sK0)` atom.
   - **The answer** reads, for example, `an unnamed Man (from "A man walks to a store.")` or `someone named "Adam"`.

Options for translate, chat and status:
- **`--vampire PATH`:** the Vampire binary. By default nl2kif uses `vampire` on the PATH, else `~/.sigmakee/bin/vampire`.
- **`--vampire-options "OPTS"`:** Vampire's options. The default is `--question_answering answer_literal`; add, for example, `--mode casc` for Vampire's portfolio mode.
- **`--no-vampire-qa`:** ask through `sumo ask` as before. That is also what happens, with a note, when Vampire doesn't run or another prover is chosen with `--prover`.

`tools/mock_vampire.py` stands in for Vampire when testing: `--vampire tools/mock_vampire.py` with `--sigma tools/mock_sigma.py`. It prints Vampire's answer and proof format. `MOCK_VAMPIRE_FORMAT=new` gives the `X->` form.

**What is assumed:** sigma-rs's CLI guide documents no option for passing extra arguments to Vampire. So nl2kif runs Vampire itself on the problem sigma-rs writes with `-k`. Vampire's question answering and its `% SZS answers Tuple` line are as Vampire documents them. The TSTP proof format (`inference(skolemisation,[status(esa),new_symbols(skolem,[sK0])],[f12])`) and sigma-rs's `s__`/`V__` symbol names were checked only against the stand-ins, not against Vampire and sigma-rs themselves.

### Chat mode: tell and ask a sigma-rs knowledge base

```
./start.sh --chat
java -cp build englishtokif.Main chat sumo.grammar --sigma-db ~/.nl2kif/sigma/SUMO.lmdb [--prover vampire] [--prover-timeout 30]
```

```
nl2kif> John is a man.
  #1 asserted: (and (instance John Human) (names "John" John) (instance John Man))
     checking it against SUMO in the background...
nl2kif> John owns a car.
  #2 asserted: (exists (?C) (and (instance John Human) (instance ?C Automobile) (names "John" John) (possesses John ?C)))
nl2kif> Who owns a car?
  read as "?WHO owns a car": (exists (?WHO) (exists (?C) (and (instance ?C Automobile) (possesses ?WHO ?C))))
  John.
    Proof: ~/.nl2kif/chat/proofs/question-2-20261127-081020.txt
nl2kif> John is a woman.
  #3 asserted: ...
  !! Statement #3 ("John is a woman.") contradicts SUMO and/or earlier statements.
    Proof: ~/.nl2kif/chat/proofs/contradiction-3-20261127-081021.txt
    /retract 3 withdraws it.
```

**Statements**
- Each statement is translated. sigma-rs validates the parser's best readings (up to `--validate-candidates`, default 5), and the first with no errors is used; if none passes, the errors are shown and nothing is asserted.
- Asserting means adding the formula to the chat's file, `~/.nl2kif/chat/NAME.kif` (`--name NAME`, default `chat`), and committing that file to the knowledge base with `sumo --db DB -f FILE load`.
- A background process then runs `sumo audit` on the statement against SUMO and everything said before. If the prover derives a contradiction, a message appears at once, even while you are typing or waiting for an answer. It names the statement and the file that holds the axioms involved and the derivation (`sumo audit --proof kif`).
- In chat mode, a named person is one constant throughout (`John`, with `(instance John Human)` and `(names "John" John)`), so separate statements about John are about the same individual.

**Questions** (anything ending in "?", or starting with who/what/which/where/is/does...)
- **Yes/no:** "Is John a man?", "Does John own a car?", "Will Mary walk?" are asked as they are. If the conjecture can't be proved, its negation is tried: a proof of that answers **No**. If neither is proved, the answer is "I don't know".
- **Who, what, which, where:** these become a conjecture with a variable for the answer: `(exists (?WHO) ...)`. "Which man owns a car?" adds `(instance ?MAN Man)`. The prover's binding is the answer, shown by its English name where the chat named it. A binding to a Skolem constant is shown as "something not named in the knowledge base".
- **Proof files:** every answer writes `~/.nl2kif/chat/proofs/question-N-TIME.txt`, with the question, how it was read, the conjecture and the prover's whole output, proof included.
- **Timeouts:** if the prover runs out of time (`--prover-timeout`, default 30 s), you are asked whether to try again for four times as long.
- **When:** "When did John walk?" asks for the time of the event: `(exists (?WHEN) (exists (?W) (and ... (equal ?WHEN (WhenFn ?W)))))`. "When did John own a car?" (a state, no event) asks for the time the formula holds: `(exists (?WHEN) (holdsDuring ?WHEN F))`. The question's clause is read without tense.
- **Modal questions:** "Can John drive?", "May ...", "Must John pay?", "Should John smoke?", "Is John allowed to drive?", "Does Mary allow John to drive?" become the modal statement above, posed as the conjecture.
- **Not supported:** why, how, would and shall questions get a message saying so.

**Commands:** `/facts` lists the statements, `/retract N` withdraws one (the file is rewritten and recommitted; sigma-rs's reconcile removes it), `/forget` withdraws all, `/timeout S`, `/proofs`, `/help`, `/quit`. With `--llm`, statements the parser can't read are simplified by the local LLM first.

The statements stay in the sigma-rs database between sessions, until retracted. Chat mode needs sigma-rs with SUMO loaded; `./start.sh --chat` sets that up. `tools/mock_sigma.py` (a toy stand-in for `sumo` with a tiny prover) lets you try the conversation without it: `chat sumo.grammar --sigma tools/mock_sigma.py --sigma-db /tmp/mockdb`.

### Alternate wordings of english_format.kif (data/english-alt.kif)

`data/english-alt.kif` holds 779 alternate format statements for 299 of the relations and functions in SUMO's english_format.kif, in the same markup. For example, for `agent` it adds "%2 carries out %1", "%2 performs %1", "%1 is done by %2" and "%1 is carried out by %2". Each statement is followed by a comment with a sample SUMO statement and its English. A mark says when nl2kif cannot yet parse that wording back.

- **Written from the meaning:** the wordings follow SUMO's documentation and argument types, not only english_format.kif's wording. Some of the originals have their arguments reversed or misnumbered compared with the documentation (`exploits`, `conditionalProbability`, `successorAttribute`, the external-concept relations, `confersRight`).
- **Checked by generating:** `java -cp build englishtokif.Main alt-formats GRAMMAR CANDIDATES.kif REPORT.tsv` takes a grammar built with the candidate file among its extra files. For each wording it makes SUMO statements with arguments of the relation's types, renders them positive and negated, and parses them back. Each rendering gets a status in the report, comparing the wording with the relation's own templates:
  - PASS: read back as the same relation;
  - OTHER:rel: the best reading is another relation with the same arguments, so the wording is ambiguous;
  - LOWER / WRONG / NONE: read back only lower down, misread, or not read at all;
  - FN: a function, so it is generated only.
- **Kept:** the wordings that read naturally and say the same thing, positive and negated, and that do not read as another relation.
- **domainEnglishFormat.kif too:** `data/domain-alt.kif` does the same for domainEnglishFormat.kif: 2344 wordings for 1182 relations and functions, written from the documentation, since many of that file's wordings are generated from the relation names. The two files are checked the same way.
- **Not loaded by default:** neither file is part of the grammar. To use it, add `data/english-alt.kif` to the grammar build's extra files.

### Family relations

Kinship nouns (mother, father, parent, son, daughter, brother, sister, sibling, uncle, aunt, niece, nephew, grandfather, grandmother, grandparent, husband, wife, spouse) are read as the SUMO relations they name. Those take the child (or the other relative) first: `(mother ?CHILD ?MOTHER)`.

| Sentence | Read as | Translation |
|---|---|---|
| Mary is the mother of John. | (data/extra-formats.kif adds "the" to "%2 is a mother of %1") | `(mother ?JOHN ?MARY)` |
| Mary is John's mother. / John's mother is Mary. | Mary is the mother of John. | `(mother ?JOHN ?MARY)` |
| Mary is my mother. | Mary is the mother of me. | `(mother ?I ?MARY)` |
| Mary is a mother. | Mary is the mother of someone. | `(mother ?H ?MARY)`, not `(instance ?MARY BiologicalAttribute)` |

- **Other nouns:** "X is Y's N" is tried as "X is the N of Y" for any noun. It is kept only when it translates without inventing a term.
- **Other wordings:** grandfather, grandmother and uncle also get an "X is the N of Y" wording.

### Appositions

An apposition is a short noun phrase between commas after a name or noun phrase, or after a comma at the end of the sentence. It is read as a copula about that phrase, and the two formulas are joined on its variable:

```
John, a carpenter, fixed the table quickly.
  = "John fixed the table quickly." + "John is a carpenter."
=> (exists (?JOHN ?T ?F) (and (instance ?JOHN Human) (instance ?T Table) (instance ?F Repairing) (names "John" ?JOHN)
     (agent ?F ?JOHN) (patient ?F ?T) (manner ?F Quick) (attribute ?JOHN Carpenter)))
```

- **What counts as one:** the apposition must begin with a determiner (a, an, the, my, his, ...) or contain a possessive. Relative clauses ("John, who is ..."), lists ("John, Mary, and Bill") and fronted phrases ("After dinner, ...") are not appositions.
- **Possessives:** a possessive is read as "the N of X". "Mark, the professor's son, is a student." gives `(son ?MARK ?P) (attribute ?P Professor)`, and "my brother" gives "the brother of me".
- **When it fails:** if either part has no translation, the sentence fails, and with `--llm` the LLM's rewrite is the backup. The prompt (data/simplify-prompt.txt) asks it to say an apposition it cannot keep as a sentence of its own, "X is NP.".
- **Weak spot:** a copula such as "Paris is the capital of France" still falls through to SUMO's general `shape` template ("%1 is %2"), and so does the apposition built from it.

### Adverbs of frequency: Likely and Unlikely

An adverb of frequency says how likely the event is, not how it is done. It is read as SUMO's `modalAttribute` with a `ProbabilityAttribute`, never as `manner`:

| Adverbs | Attribute |
|---|---|
| usually, often, frequently, generally, normally, typically, commonly, mostly | `Likely` |
| rarely, infrequently, seldom, hardly ever, scarcely ever | `Unlikely` |

```
John usually eats bread.
=> (exists (?JOHN) (and (instance ?JOHN Human) (names "John" ?JOHN)
     (modalAttribute (exists (?B ?E) (and (instance ?B BreadOrBiscuit) (instance ?E Eating) (agent ?E ?JOHN) (patient ?E ?B))) Likely)))
```

- **Where the adverb goes:** before the verb, at the end of the clause ("John eats bread infrequently."), or first with a comma ("Usually, the dog barks.").
- **What is inside:** the subject is quantified outside the modal formula, as with "can" and "may", so a later "he" can refer to John. What the clause introduces (the bread, the eating) stays inside.
- **Tense:** the clause is read without tense, since it says what is usual.
- **The weather:** "It is rarely cold." wraps the whole weather formula.
- **Templates win:** a SUMO template that contains the adverb itself ("a %1 is typically a part of a %2", typicalPart) takes precedence.
- **Not handled:** a negated sentence ("John does not usually ...") or one with "never" is left to the other readings.

### Co-reference in chat mode: discourse representation structures

Chat mode keeps a discourse in the manner of Discourse Representation Theory (DRT). Each asserted statement is a DRS: a box of discourse referents and the conditions on them. Pronouns in later sentences (he, him, she, her, it, they, them; his, her, its, their) refer back to those referents.

```
nl2kif> John went to the store.
  #1 asserted: (exists (?JOHN ?S ?W) (and (instance ?JOHN Human) (instance ?S Store) (instance ?W Translocation) (names "John" ?JOHN) (agent ?W ?JOHN) (destination ?W ?S)))
     DRS: + x1 = John  (Human, male, singular, subject)
     DRS: + x2 = the store  (Store, a thing, singular)
nl2kif> He bought bread.
  "He" refers to x1 (John), from the DRS of sentence 1 "John went to the store.":
      [ x1, x2 |
        (instance ?JOHN Human)
        ...
      ]
  (read as: John bought bread.)
  #2 asserted: (exists (?JOHN ?B ?B2) (and (instance ?JOHN Human) (instance ?B BreadOrBiscuit) (instance ?B2 Buying) (names "John" ?JOHN) (agent ?B2 ?JOHN) (patient ?B2 ?B)))
     DRS: x1 (John) mentioned again
     DRS: + x3 = the bread  (BreadOrBiscuit, a thing, singular)
```

- **Referents:** a statement's accessible entities. These are the ones at the top of its box: not events, and not ones inside a negation, a conditional, "every" or "or", which DRT makes inaccessible. Each gets a label (x1, x2, ...), its most specific class, its name, its gender and its number. A message is printed as each one is added; one referred to again is "mentioned again", not added twice.
- **Resolving a pronoun:**
  - **Agreement.** Gender comes from a first name's sex, from Man/Woman/Boy/Girl, or from a `Male`/`Female` attribute. "he" and "she" prefer people of that sex; an animal of unknown sex is a last resort, and "it" is never a person. Number counts too: "they" needs a plural.
  - **SUMO's types and relation constraints.** Each candidate is put in the pronoun's place ("It barked." becomes "The dog barked.") and the sentence is parsed again. The grammar's types, the ProcessTypes rows and the relations' argument types then decide: Barking needs a canine, Eating needs food. The reading must keep the candidate's class ("John ate the dog" must not read the dog as a hot dog). A possessive is checked against the argument types of the relations its variable fills.
  - **Tense, recency and salience.** A referent of a recent sentence, one in the same tense, and a subject rank higher.
  - **Distinct referents:** two different pronouns in one clause refer to different things ("She fed it."), unless one is reflexive.
- **Definite descriptions:** "the professor" refers to a named referent that an earlier sentence described with `(attribute ?X Professor)` or an instance of that class ("John is a professor.", "John, a carpenter, ..."). It is rewritten to the name: "Mark, the professor's son, is a student." is read as "Mark, John's son, is a student.". When "the table" repeats an unnamed referent's noun, it is the same referent ("mentioned again"), not a new one. What a later sentence says about a referent (an apposition, "X is a Y") is added to its conditions.
- **Printed:** the DRS each resolution used, and the candidates that were possible but less likely.
- **Translation:** the rewritten sentence carries the referent's identifying conditions, `(instance ?JOHN Human) (names "John" ?JOHN)`. A possessive's variable is replaced with them. Questions are resolved too: "Where did he go?" becomes "Where did John go?".
- **Commands:** `/drs` shows the discourse; `/forget` clears it along with the statements. The discourse belongs to one chat session.
- **Names:** named people in chat are now variables with `names`, as in translate mode. `chat --named-individuals` makes them constants, so that separate statements about "John" are about one individual for the prover.
- **Tests:** discourse tests in `tests/nl2kif-tests.txt` put the earlier sentences on `& ` lines before the sentence whose pronouns are resolved.

### The transcript, and asking whether translations are right

Every run of `translate` appends each sentence and its translations to a permanent transcript, `~/.nl2kif/transcript.txt` (created with its folder on first use). It is never overwritten.

After each translation, `translate` asks:
- One reading: `Is this translation correct? [y]es / [n]o / Enter to skip`.
- Several readings (`-n 3`): they are numbered, and it asks `Which translations are correct?`. Answer with numbers (`1`, `1 3`), `all`, `none`, or Enter to skip.
- No reading: whether there should have been one.

After a "no", you can type the correct SUO-KIF on one line, or press Enter. Ctrl-D or `q` stops the questions for the rest of the run; translations are still logged.

Run without sentences, `translate` gives a `> ` prompt for typing sentences one at a time. When sentences are piped in (`translate sumo.grammar < sentences.txt`), the questions go to your terminal instead of standard input. When there is no terminal at all (a script, cron), nothing is asked and translations are logged as "not judged".

The transcript uses the test-file format of `tests/nl2kif-tests.txt`, so it doubles as a growing test suite:

```
# ---- 2026-11-26T12:35:09
## options: --tense ignore
# note: the user confirmed reading 1 of 2
Mary gave John a book.
=> (exists (?MARY ?JOHN ?B ?G) (and ... (destination ?G ?JOHN)))
!> (exists (?JOHN ?B ?G) (and ... (agent ?G Mary) ...))
```

- `=>`: a translation you confirmed or typed in.
- `!>`: a translation you said was wrong.
- `## options:`: the tense and ProcessTypes options in force, so the translation can be reproduced.
- `# input:`: when the LLM simplifier rewrote the sentence, the original input.

`java -cp build englishtokif.Main status sumo.grammar ~/.nl2kif/transcript.txt` replays it. A confirmed translation that still comes out passes. A translation you marked wrong that still comes out shows as Wrong.

Options:
- `--transcript FILE` uses another file.
- `--no-transcript` keeps no transcript.
- `--no-ask` logs without asking.

The transcript stays on your computer.

### Test performance status

```
java -cp build englishtokif.Main status sumo.grammar                 # tests/nl2kif-tests.txt -> status.html
java -cp build englishtokif.Main status sumo.grammar --selftest -o status.html   # plus 2,312 template round trips
```

`status` translates every test problem and writes one self-contained HTML page:
- **Summary:** the pass rate, counts by status, and translation times (median, 95th percentile, slowest, total, plus grammar loading).
- **By category:** a table of results per category.
- **Results:** every test, which you can filter by status, category or text, and sort by time. Each one opens to show the reason it failed, the expected and actual translations, the other readings the parser found, the ProcessTypes rejections, and where the test is defined.

Statuses:

| Status | Meaning |
|---|---|
| Pass | The best reading is the expected one (or ties with it for the best score). |
| Ranked lower | The expected reading was found, but another one scored higher. |
| Wrong translation | The expected reading isn't among the ten best. The reason lists the statements it lacks and the ones it has instead, any new terms it invented, and the ProcessTypes rejections. |
| No translation | Nothing parsed. The reason names any words the lexicon doesn't know, or says that every word is known and no construction covers the sentence. |
| Should have no translation | The test expects no reading (`=> (none)`), as for "The dog walks." when Walking requires a Human, but one was produced. |
| Timed out / Error | The translator took longer than `--timeout` seconds (default 60), or failed. |
| Wrong answer | A question test whose question translated as expected, but the prover's answer is not one of its `?>` answers. The reason gives both, and the reading that was proved. |
| Unchecked | The test has no expected translation yet; its translation is shown. A question test's answer is also unchecked when `status` has no `--sigma`. |

Translations are compared up to variable names, the order of conjuncts and disjuncts, and the order of quantified variables, so `?JUMP` and `?J` match. Times are wall-clock parse times, measured after a warm-up sentence.

`tests/nl2kif-tests.txt` holds the test problems; its header explains the format (`## category:`, `## options:` for things like `--tense now`, the sentence, `=>` expected translations, `# note:`). Options for status:
- `--process-types FILE|none` sets the default sheet.
- `--baseline OUT` writes the tests back with their current translations as the expected ones, as a starting point when adding many tests.
- Other test files can be given instead of the default.

**Question-answer tests.** A question test lists the statements to answer from (`+` lines), then the question, optionally its expected conjecture (`=>`), and its acceptable answers (`?>`):

```
## category: Question answering
## options: --tense ignore
+ Adam flew to Scotland last June.
Where did Adam fly?
=> (exists (?WHERE) (exists (?ADAM ?F) (and ... (destination ?F ?WHERE))))
?> Scotland
```

- **How it runs:** the statements are translated (their best reading) and given to the prover with the question, for that test only. The question is read and answered the same way as in translate and chat modes.
- **Answers:** yes, no, unknown, a constant, `someone named "Adam"`, or `during June` for a when-question. Case, quotes and a final full stop don't matter.
- **Checking answers needs sigma-rs:**
  ```
  java -cp build englishtokif.Main status sumo.grammar --sigma ~/.sigmakee/bin/sumo --sigma-db ~/.nl2kif/sigma/SUMO.lmdb
  ```
  Also: `--prover NAME`, and `--prover-timeout S` (default 30). Without `--sigma`, only the conjectures are checked, and the answers are reported unchecked.
- **The toy prover** (`--sigma tools/mock_sigma.py`) is enough for the tests that need no SUMO axioms. "Is John an animal?" needs SUMO's taxonomy, so it passes only with the real prover.
- **`--baseline`** also writes each question test's current answer as a `?>` line.

### Checking translations with sigma-rs

**sigma-rs's home.** sigma-rs 2.x reads SigmaKEE's `$SIGMA_HOME/KBs/config.xml` on every command, even without `-c`, and stops if it is incomplete: "`sumokbname` (the default KB) is required". nl2kif passes `--db` and `-f` and needs none of that file, so sigma-rs runs with `SIGMA_HOME` set to a private home, `~/.nl2kif/sigma/home`. Your `~/.sigmakee/KBs/config.xml` is neither read nor changed. To choose another home, set `NL2KIF_SIGMA_HOME`. If a sigma-rs version insists on a config.xml, start.sh writes a minimal one in the private home. The Java commands use that home whenever it exists.

Two optional checks use the `sumo` command of [sigma-rs](https://github.com/ontologyportal/sigma-rs), the Rust SigmaKEE. Install it, then load SUMO into its database once:

```
curl -fsSL https://raw.githubusercontent.com/ontologyportal/sigma-rs/main/install.sh | bash
sumo config --declare --kb SUMO -f Merge.kif -f Mid-level-ontology.kif     # or every constituent you use
sumo -c --git https://github.com/ontologyportal/sumo load
```

**`--validate`** runs `sumo validate FORMULA` on each of the parser's best readings (`--validate-candidates K`, default 5). That is sigma-rs's parse and semantic check: arity, argument types against `domain`/`range`, unknown symbols and the rest of its diagnostics. Readings are then reordered by fewest errors, then fewest warnings, with the parser's own ranking breaking ties. The output shows the counts beside each reading; the log has sigma-rs's messages for every reading checked, and says when sigma-rs overruled the parser's first choice.

**`--check-consistency`** asks a theorem prover whether the chosen reading contradicts SUMO. The formula is written to a temporary `.kif.tq` bundle and checked with `sumo audit BUNDLE --json`, which saturates the formula's SInE neighbourhood of the knowledge base. `--prover native|vampire|eprover|embedded` picks sigma-rs's prover backend (`native` is SUPr; `vampire` is its subprocess backend and needs `vampire` on the PATH; `eprover` needs E); without it, sigma-rs's configured default is used. `--prover-timeout S` limits the search (default 30 s). A contradiction is shown with the SUMO axioms that produce it:

```
Some primates are not mammals.
  => (exists (?P) (and (instance ?P Primate) (not (instance ?P Mammal))))
  !! contradicts SUMO: the prover derived a contradiction
       Merge.kif:...  (subclass Primate Mammal)
       the translation  (exists (?P) (and (instance ?P Primate) (not (instance ?P Mammal))))
```

"No contradiction found" means none was found within the time limit, not that the sentence is consistent with SUMO. The contradiction check only reports; it does not change the choice of reading, because a contradiction may be in the English itself (as above) rather than in the translation.

How sigma-rs is run:
- `--sigma PATH` sets the binary (default `sumo` on the PATH).
- `--sigma-db DIR` sets its database (default: its configured `<editDir>/<kb>.lmdb`).
- `--sigma-arg ARG`, repeatable, passes other global arguments, for example `--sigma-arg --config --sigma-arg ~/.sigmakee/config.xml`, or `--sigma-arg -f --sigma-arg my-terms.kif` to add a file of your own.
- With `--tense now`, `data/tense.kif` (which declares `Now`) is added automatically.

Each check is one `sumo` process, so validating five readings of every sentence costs five KB openings per sentence. With an LMDB database that is fast, but without one sigma-rs parses SUMO each time.

Proper names that the translation introduces as constants (`NarendraModi`) are not in SUMO. Expect an unknown-symbol warning for them, the same for every reading.

`tools/mock_sigma.py` imitates the output of `sumo validate` and `sumo audit --json` with toy rules, to try the options without sigma-rs: `--sigma tools/mock_sigma.py`.

### the Frontier model LLM (the default simplifier)

Sentences the grammar cannot read are rewritten by a language model and read again (see the
next section). By default that model is a Frontier model LLM (`DEFAULT_MODEL` of the Frontier module,
through the provider's Messages API), once you have authorized it; the local model (Ollama, or
any `--llm SPEC`) is the fallback.

**Authorization.** Frontier model LLM is never used without your consent. The first time `start.sh` (or
`wiki2kif.sh`, which runs it) starts at a terminal, it explains that the sentences, with the
instructions in `data/simplify-prompt.txt`, would be sent over the internet to Anthropic's
API under your API account and billed to it, and asks *Use Frontier model LLM to simplify sentences?
[Y/n]*. If you say yes and no API key is set, it asks for one (made at
the provider's API key page (its address is printed); typed without being shown) and offers to keep it
in `~/.nl2kif/anthropic-api-key`, readable only by you. Otherwise set `ANTHROPIC_API_KEY`.
The answer is kept in `~/.nl2kif/frontier.properties` (`NL2KIF_HOME` moves both files):

```
java -cp build englishtokif.Frontier -a     # ask again (and for a key)
java -cp build englishtokif.Frontier -r     # take the authorization back
java -cp build englishtokif.Frontier -s     # say what is authorized and where the key comes from
```

Without an authorization, or without a key, or with no terminal to ask at, the local model
is used, and the scripts say why.

**The token budget.** When they start, `start.sh` and `wiki2kif.sh` query Frontier model LLM
(`Frontier -c`, a request of a few tokens) for how much of the token budget is used and
when it resets, from the API's rate limit headers (`anthropic-ratelimit-tokens-*` and the
input and output token limits; with a subscription, the `anthropic-ratelimit-unified-*`
headers of the 5-hour and 7-day windows). They print, for example:

```
==> Checking the frontier model (Frontier model LLM)
    Frontier model LLM's token budget (tokens limit): 80% used, 20% left; it resets at 2026-11-29 14:17:00 PST
    notice: 75% of Frontier model LLM's token budget (tokens limit) is used (80% now). It resets at 2026-11-29 14:17:00 PST.
    ✓ sentences are simplified with the Frontier model LLM; the local model is the fallback
```

A notice is given at 50%, 75% and 90% used, with the reset time. At 95% the local model is
used instead. The translator reads the same headers on every reply, so the notices and the
switch also happen during a long run (a Wikipedia page, a chat); when the budget resets,
Frontier model LLM is used again. A request to Frontier model LLM that fails is answered by the local model.

Note that what an API key's headers report is its rate limits, whose periods are short (the
tokens per minute); the monthly spend limit of an account is not reported by the API.

**Options** (translate and chat; start.sh and wiki2kif.sh pass them on):

| Option | Meaning |
|---|---|
| `--frontier` | use Frontier model LLM when it is authorized (the default) |
| `--no-frontier` | use only the local model of `--llm` |
| `--frontier-model M` | the Frontier model LLM model (default: `DEFAULT_MODEL` of the Frontier module; start.sh also reads `NL2KIF_FRONTIER_MODEL`) |
| `--frontier-url URL` | the provider's API (default `ANTHROPIC_BASE_URL`, else `https://api.anthropic.com`) |
| `--llm frontier:MODEL` | Frontier model LLM as the only model, with no fallback and no budget switch |

`./start.sh --no-frontier` and `./wiki2kif.sh --no-frontier` skip Frontier model LLM; `--no-llm` turns off
both models. `tools/mock_frontier_server.py` stands in for the provider's API in the unit tests
(its replies and budgets are made up).

### Simplifying free English with a local LLM

`--llm` puts a large language model running on your own machine in front of the parser. It rewrites sentences the parser can't read into the restricted English, and the parser checks every rewrite:

```
java -cp build englishtokif.Main translate sumo.grammar --tense now --llm ollama:llama3.1:8b \
     "She was bitten by a dog while she was walking to school."
She was bitten by a dog while she was walking to school.
  simplified: A dog bit a woman and the woman was walking to a school.
  => (exists (?D ?W ?B ?S ?W2) (and (instance ?D DomesticDog) (instance ?W Woman) (instance ?B Biting) ...
```

Three ways to reach a model, none of which leaves your machine:

| `--llm` | Talks to | Default address |
|---|---|---|
| `ollama:MODEL` | [Ollama](https://ollama.com) (`ollama pull llama3.1:8b`, then `ollama serve`) | `http://localhost:11434` |
| `openai:MODEL` | any server with the OpenAI chat-completions API: llama.cpp's `llama-server -m model.gguf`, LM Studio, vLLM, LocalAI | `http://localhost:8080` |
| `command:CMD` | a program run per request: the conversation as text on stdin, the answer on stdout, e.g. `command:llama-cli -m model.gguf -no-cnv --temp 0 -f /dev/stdin` | |

`--llm-url URL` gives another address (LM Studio uses `http://localhost:1234`); for a server that wants a key, set the `LLM_API_KEY` environment variable. Requests use temperature 0. A reasoning model's `<think>…</think>` section is dropped.

How each sentence is handled:
1. With `--simplify auto` (the default) the sentence is parsed as given first. If it has a reading that invents no new SUMO terms (names explained by `names` don't count), it is used as is and the model is not asked.
2. Otherwise the model gets the instructions in `data/simplify-prompt.txt` and the sentence. Those instructions describe the restricted English, how to rewrite what it lacks (pronouns, relative clauses, passives, "because", adverbs before the verb), and give examples. They also say to join several facts with "and" so that "the woman" can refer back to "a woman".
3. Each sentence of the rewrite is parsed. If one has no reading or invents terms, the model is told which sentence and why, and asked again, up to `--llm-attempts` times (default 3). It stops early if the model repeats itself.
4. The rewrite with the fewest problems is used. If none does better than the input, the input is kept.

`--simplify always` sends every sentence to the model, but still keeps the input when the rewrite reads worse. `--llm-prompt FILE` replaces the instructions, for example to add examples from your own domain. `--llm-timeout S` sets the seconds allowed per request (default 120).

The log records, for each sentence, the input, every rewrite with the parser's objections to it, which one was used, and any model error. If the model can't be reached, the sentence is translated as given and the error is reported.

The model only rewrites English; the parser still does all the translation, so the output never contains a term the model made up. But a rewrite can lose or change meaning. "Narendra Modi, India's prime minister, quickly approved the controversial bill" may come back as "Narendra Modi approved the bill", which drops a fact. Read the `simplified:` lines. Small models (7–8B parameters) follow the instructions reasonably; larger ones lose less.

`tools/mock_llm_server.py` answers like Ollama or an OpenAI-compatible server with canned rewrites, to try the plumbing without a model: `python3 tools/mock_llm_server.py 11434`.

### Names SUMO and WordNet don't know

A run of capitalized words that no SUMO term or WordNet entry covers is read as a proper name (`NamedEntities`), and its type is guessed from the name itself:

| Evidence | Example | Translation |
|---|---|---|
| a known first name | "John" | a referent: `(instance ?JOHN Human) (names "John" ?JOHN)` |
| a final noun naming a SUMO class | "Roaring Creek" | `(instance ?RC Creek) (names "Roaring Creek" ?RC)` |
| a place word first | "Lake Tahoe", "Mount X" | the class of that word |
| a company suffix | "Acme Widget Inc." | `(instance ?AWI Corporation)` |
| a title or office | "Dr. Priya Raman", "President Zelensky" | the person, without the title: `(instance PriyaRaman Human) (names "Priya Raman" PriyaRaman)` |
| two or three other capitalized words | "Narendra Modi" | a person, as an individual constant: `(instance NarendraModi Human) (names "Narendra Modi" NarendraModi)` |
| one unknown word | "Kyiv", "Zelensky" | an individual with a name and no type of its own |

A single unknown name is typed by the slot that accepts it: as the subject of `Walking` it is `(instance Zelensky Human)`, because the sheet requires a Human there. Names made of words the lexicon already knows are still recognized mid-sentence ("into Roaring Creek"), but at the start of a sentence a capital proves little, so there they are only a weaker reading. With `--strict`, which allows no new symbols, a person becomes a variable with `names` instead of a constant.

So, with the default sheet:

```
Narendra Modi approves the bill.
  => (exists (?B ?A) (and (instance NarendraModi Human) (instance ?B Object) (instance ?A ExpressingApproval)
       (names "Narendra Modi" NarendraModi) (attribute ?B LegislativeBill) (agent ?A NarendraModi) (patient ?A ?B)))
John jumps into Roaring Creek.
  => (exists (?JOHN ?RC ?J) (and (instance ?JOHN Human) (instance ?RC Creek) (instance ?J Jumping)
       (names "John" ?JOHN) (names "Roaring Creek" ?RC) (agent ?J ?JOHN) (destination ?J ?RC)))
```

`LegislativeBill` is a `DeonticAttribute` in SUMO, not a class (its axioms say `(attribute ?TEXT LegislativeBill)`), so "the bill" is an object with that attribute.

When a ProcessTypes sheet is in use, a relation template whose arguments don't fit its types no longer stops an event reading of the same verb. SUMO's `approves` relates two `CognitiveAgent`s, so "approves the bill" can be the process `ExpressingApproval`, which the sheet then vets. Without a sheet, templates take precedence as before.

### Case roles from the ProcessTypes spreadsheet

When a verb is translated as a SUMO process ("John eats with a fork" → an instance of `Eating`), the case roles of its subject, object, recipient and prepositional phrase are taken from the spreadsheet's rows for that process. A process with no rows of its own uses the rows of its nearest superclass that has some; a process with none at all is unrestricted, as without a sheet.

An interpretation is kept only if one row admits all of its parts:
- the subject must be of the row's subject class, and gets the row's role (`agent`, `experiencer`, `patient`, `instrument`, or `causes`, which is written `(causes X ?E)`);
- a direct object needs an object column with no preposition, and its class must fit;
- "gave John a book" needs a recipient: a row's indirect object with "to"/"for", or an object whose role is `destination`;
- a prepositional phrase whose preposition the row names must fit that column's class and gets its role ("John gets on the boat": `Boarding`, `WaterVehicle`, `destination`). A phrase the row does not name is placed by the general rules of `data/PrepositionRules.csv` (with + agent → `agent`, with + object → `instrument`, in/at → `eventLocated`, to → `destination` for motion and exchanges, and so on), or rejected if none applies;
- attribute columns (subject/object/indir. obj. attribute) add `(attribute X Attr)`, so a `ComputerUser` subject is a Human with that attribute.

A filler fits a class if it is an instance or subclass of it, or a more general noun that could denote one ("an animal" for a Human slot). Fillers the grammar has no type for are let through. Times ("on Thursday") are never case-role fillers; they become `(during (WhenFn ?E) ?T)` as before.

The spreadsheet's verb forms and helper verbs are words for their process too, so "eats" can be `Eating` from WordNet or `Suhur` from the sheet, and the rows decide.

Rows matched by a specific column score a little higher, so "John eats with a fork" takes the `Fork instrument` row and "John eats with Mary" the `Human agent` row.

**The log** lists, for each sentence, every process that a likelier interpretation of the words would have used and the sheet ruled out, with the sheet's line numbers and the reason for each row (up to four):

```
== The dog walks.
   "The dog walks": rejected Walking for "walks" (WordNet sense of "walk") -- no row of 6 fits:
   line 2390 (subject Human agent): the subject "The dog" is a DomesticDog, not a Human | ...
   result: (exists (?D ?W) (and (instance ?D Human) (instance ?W Walking) (agent ?W ?D)))
```

To use a different sheet, give its path: `--process-types my-sheet.csv`. It needs the same first eleven columns (verb, subject class, CaseRole, object class, CaseRole, preposition, indir. obj. class, CaseRole, preposition, helper verb, verb form); the attribute columns are found by their header names and may be left out.

A directory argument means every top-level `.kif` file in it, except `tinySUMO.kif`, `tinyHOL.kif` and `tinyIntSUMO.kif`, which are cut-down test copies of Merge.kif. If the directory has a `WordNetMappings` subdirectory, the WordNet mappings are loaded too. `--wordnet DIR` names another mapping directory, and `--no-wordnet` leaves WordNet out.

`sumo.grammar` in this folder is already built that way, from the 73 ontology files of SUMO commit `28851d6` plus the three files in `data/`:

| | |
|---|---|
| statements read | 1,814 format, 27,741 termFormat, 40,467 instance, 10,180 subclass, 2,286 subAttribute, 386 subrelation, 3,972 domain/domainSubclass, 349 range/rangeSubclass |
| WordNet | 122,718 noun sense phrases, 7,961 new named individuals, 11,529 verbs, 19,710 adjectives, 4,215 adverbs |
| grammar | 1,814 templates, 11,422 states, about 155,000 term phrases, 58,000 typed terms; a 12 MB file |
| build time | about 7 seconds |
| parse time | a typical sentence takes well under 0.1 s; a 25-word sentence with if/or/and about half a second |

To build a smaller grammar from particular files, list them instead of the directory, for example `Merge.kif data/english_format.kif …`.

## What the grammar covers

**Sentences**
```
S      := "if" S "then" S | Disj
Disj   := Conj ("or" Conj)*
Conj   := Clause ("and" Clause)*
Clause := any format template, positive or negated
```
An "and" inside a template ("%1 and %2 overlapsSpatially") competes with sentence-level "and". The scorer picks the better reading.

**Noun phrases in argument slots**

| English | SUO-KIF |
|---|---|
| a termFormat phrase: `my wheel` | `MyWheel` |
| `a` / `an` + class: `a table` | `?T` with `(instance ?T Table)` |
| `some` + class: `some man`, `some primates` | an existential that also scopes over the clause's negation |
| `every` / `each` / `all` + class | a universal: `(=> (instance ?M Man) …)` |
| `no` + class | `(not (exists (?M) (and (instance ?M Man) …)))` |
| `a few` / `several` + class | a collection of more than one, each member satisfying the clause (see Quantifiers) |
| bare plural: `cars` | an existential, like `a car` |
| `the` + class: `the book` | the earlier variable of that class if one is in scope, otherwise a new one |
| `I`, `me` | `?I` with `(instance ?I Human)`; one speaker per sentence |
| `you` | `?YOU` with `(instance ?YOU Human)` |
| `here`, `there` | `?HERE` / `?THERE` with `(instance … Object)` |
| `my` / `your` + class: `my book` | `?B` with `(instance ?B Book) (possesses ?I ?B)` |
| a function template: `the arcsine of 0.5` | `(ArcSineFn 0.5)` |
| a number or `?var` | itself |
| anything else | a new CamelCase symbol, reported as a "new term" |

**Scope**

Each clause yields a box of referents and conditions, in the style of Discourse Representation Theory.
- Conjoined clauses share one `exists`.
- Negation covers a clause's indefinites but not the presupposed referents (I, you, here, there, my X, the X).
- In `if A then B`, the variables from A are left free in the antecedent, which SUO-KIF reads as universally quantified. B can refer to them, and new variables in B are existentially quantified inside the consequent.

**Quantifiers**

Quantified noun phrases take scope in the order they appear: "every man owns a car" means each man owns a possibly different car, and "a man owns every car" means one man owns them all.

Under a clause's own negation:
- `every`, `no`, `a few` and `some` keep wide scope: "some primates are not mammals" → `(exists (?P) (and (instance ?P Primate) (not (instance ?P Mammal))))`.
- Plain `a` and bare plurals fall inside the negation: "I don't want a book".

Universals:
- At the outermost level of the formula, a universal leaves its variables free. SUO-KIF reads free variables as universally quantified, so no `forall` is written.
- Anywhere else (inside an `exists`, a `not`, an antecedent, or a collection) the `forall` is written out: "I want every book" → `(exists (?I) (and (instance ?I Human) (forall (?B) (=> (instance ?B Book) (wants ?I ?B)))))`.

"a few X" and "several X" mean a collection with more than one member, all of which satisfy the clause. This uses only Merge.kif vocabulary: `Collection`, `CardinalityFn`, `member`, `greaterThan`. It does not encode the "not many" sense of "a few".

The copula with a class noun ("is a mammal", "are mammals"):

| English | SUO-KIF |
|---|---|
| every/each/all X is/are (a) Y | `(subclass X Y)` |
| no X is (a) Y; every X is not (a) Y | `(disjoint X Y)` |
| some X are Y; a few X are Y | `instance`, under the subject's quantifier |
| I am a man; my wheel is a wheel | `(instance … Man)`, `(instance MyWheel Wheel)` |

Plural nouns are made singular to look them up ("primates" → primate, "men" → man, "boxes" → box).

**WordNet**

`WordNet.java` reads `WordNetMappings30-{noun,verb,adj,adv}.txt`. Each line is a WordNet data record followed by `&%Term` and a mark:

| Mark | Meaning | How it is used |
|---|---|---|
| `=` | the synset is equivalent to the SUMO term | the term is a sense of each word in the synset |
| `+` | the synset is subsumed by the SUMO term | the same, with the more general term |
| `@` | the synset is an instance of the SUMO term | nouns: a named individual ("Paris, Texas" → instance of `City`); adjectives and adverbs: an attribute of that class |
| `:` `[` `]` | the complement of `=` `+` `@` | adjectives and adverbs: a negated attribute; nouns (45 synsets) are not used |

What each part of speech becomes:
- **Nouns** join the main lexicon.
  - A synset mapped to an attribute ("physicist" → `Physicist`, a `Profession`) reads as a holder with that attribute: "Einstein is a physicist" → `(attribute Einstein Physicist)`, and "a physicist" → a Human with `(attribute ?P Physicist)`.
  - A named individual gets the synset's first word as its symbol. If SUMO already has a symbol by that name and it is an instance of the mapped class, as `Einstein` (a `Man`) is, the phrase is added to it. If the existing symbol is something else (SUMO's `Paris` versus Paris, Texas), the sense is not used.
- **Verbs** give event clauses (see below).
- **Adjectives** give `(attribute X A)`, both in predicates ("my car is red") and before nouns ("a red car").
- **Adverbs** give `(manner E A)` on an event.

Other resources from the same directory:
- `noun.exc` and `verb.exc`: irregular forms ("men", "went").
- `stopwords.txt`: these words get no noun, adjective or adverb senses, since WordNet would otherwise read "a" as ångström and "I" as iodine. Verbs keep their senses.
- `FirstNames.csv`: names not otherwise known become instances of `Human`.

**Word sense guesses, and how types override them**

Each phrase → symbol entry has a prior from 0 to 1:
- 1 for a SUMO `termFormat`;
- 0.5 for a phrase made from the symbol's name;
- for WordNet, the word's share of sense weight on synsets mapped to that symbol. A sense's weight is its SemCor tag count from `index.sense`, plus 0.5 / sense number, so that untagged senses still count.

For verbs, WordNet's sentence frames from the mapping files are further evidence. A sense with no frame of the clause's shape (intransitive, transitive, or "Somebody ----s somebody something") keeps a tenth of its prior.

A reading gains at most 0.5 × prior. Every argument that fits its `domain`/`range` type gains 1, and every known misfit loses 1. So a type constraint always overrides a frequency guess:
- "a house is near a river" → `House` (prior 1);
- "a house employs a man" → `Group`/`Corporation` (priors about 0.014), because `employs` needs an `AutonomousAgent`.

**Event clauses**

SUBJ [doesn't] VERB [[RECIPIENT] OBJECT] [PREPOSITION NP] [ADVERB], for a verb with a WordNet sense:
- If the verb's term is a kind of `Process`, the clause becomes a Davidsonian event: `(exists (?W) (and (instance ?W Walking) (agent ?W ?M) …))`.
  - The subject's role is whichever of `agent`, `experiencer` and `patient` its type fits ("The ice melts" → `patient`).
  - The object is the `patient`, and a first object is the recipient (`destination`).
  - to/into → `destination`, from → `origin`, with → `instrument`, in/at → `eventLocated`.
  - Event variables take scope inside every noun phrase quantifier.
- If the verb's term is a relation, the clause becomes `(relation SUBJ OBJ)`.
- Event clauses are tried only when no template matches the clause, because a template is SUMO's own wording for its relation. "I want my car" stays `(wants ?I MyCar)`.

**Tense**

Past, past progressive, present, present progressive, future and future progressive are recognized in templates, in the copula and in WordNet event clauses. The templates are written in the present tense, so their words also match tensed forms:
- "is" matches was/were and "will be";
- "doesn't" matches didn't and "will not";
- a verb such as "owns" matches owned, "will own", and is/was/"will be" owning.

Negated forms are handled too, including "won't be walking".

A **process** (a WordNet event) relates its time to now:

| Tense | `--tense now` |
|---|---|
| present, present progressive | `(during Now (WhenFn ?W))` |
| past, past progressive | `(earlier (WhenFn ?W) Now)` |
| future, future progressive | `(earlier Now (WhenFn ?W))` |

A **state** is a formula, placed in time with `holdsDuring`:

| Tense | `--tense now` |
|---|---|
| present | `(holdsDuring Now φ)` |
| past | `(exists (?T) (and (instance ?T TimeInterval) (earlier ?T Now) (holdsDuring ?T φ)))` |
| future | the same with `(earlier Now ?T)` |

Inside a state:
- Indefinites ("a car") and the clause's negation go inside φ.
- Names and other presupposed referents stay outside.
- every/no/some/a few take scope over the time.

So "every man owned a car" gives each man his own `?T`.

In an if/then antecedent, the variables inside φ are left free, so the consequent can refer back to them: "If a book was on a table then I wanted the book".

Present-tense statements about abstract things stay timeless: "(1 + 2 + 3) is greater than 5", "all primates are mammals".

Simple and progressive forms of the same tense give the same formula, as in the specification's "John will be walking" example.

**Times and dates**

A time phrase can come after a clause, or before it followed by a comma:

| Phrase | Time class |
|---|---|
| in 2024 | `(YearFn 2024)` |
| in May 2024 | `(MonthFn May (YearFn 2024))` |
| in November | `November` |
| on November 25, 2024 / on 25 November 2024 / on 2024-11-25 | `(DayFn 25 (MonthFn November (YearFn 2024)))` |
| on Monday | `Monday` |
| at 3:30 pm / at noon | `(MinuteFn 30 (HourFn 15 Day))` / `(HourFn 12 Day)` |
| at 3:30 pm on Monday | `(MinuteFn 30 (HourFn 15 Monday))` |
| today, yesterday, tomorrow | with `--tense clock`, that day's `DayFn`; otherwise a `Day` related to `Now` by `during` / `meetsTemporally` |

The time is written `(instance ?T class)`, not `(equal ?T …)`, because SUMO declares these functions with `rangeSubclass`: `(YearFn 2024)` is a class of years, and SUMO's own axioms always write `(instance ?YEAR (YearFn ?Y))`. A date replaces the tense relation to `Now`:
- a state: `(instance ?T TimeInterval) (instance ?T (YearFn 2024)) (holdsDuring ?T φ)`;
- a process: `(during (WhenFn ?W) ?T)`.

`data/tense.kif` declares `Now`, which SUMO does not define, as a `TimeInterval`, so that `during` and `earlier` accept it.

**Names**

A capitalized first name from `FirstNames.csv` (plus any capitalized words after it) is a person: "John" → `(instance ?J Human) (names "John" ?J)`. The same name in one sentence is the same person.

**Template markup**

All of SigmaKEE's markup that appears in English templates is supported:
- `%1…`, `%n`, `%n{…}`, `%p{…}`, `&%`, `%%`.
- Glued suffixes such as `want%p{s}` and `is%n{n't}`.
- `%*{range}[delim]` list slots, which take two or more terms ("animal is exhaustively partitioned into vertebrate, invertebrate and worm" → `(partition Animal Vertebrate Invertebrate Worm)`, "(1 + 2 + 3)" → `(AdditionFn 1 2 3)`).
- Suffixes on arguments (`%1s`, `%2th`, `%2(s)`): "3 meters" → `(MeasureFn 3 Meter)`.

Question markup (`%qp{…}`, `%qn{…}`, used in nlg_supplement_formats.kif) is dropped, since the input is statements. A question template that asks for an argument instead of stating it ("%qp{What} account is at %2") is skipped with a warning; 7 are.

A relation form that prints no words besides its arguments would match any phrase, so `build` leaves it out and says so. The only one is `documentation` "%n %3". A wordless function form such as MeasureFn "%1 %2(s)" is kept, but it is accepted only when every argument fits its domain.

**Types**

Argument types are taken from these statements, with the meaning SUMO's own axioms give them:
- `instance` and `subclass`: what a term is an instance of, including every superclass.
- `subAttribute`: `(subAttribute A1 A2)` with `(instance A2 C)` gives `(instance A1 C)`. Most attributes reached through `subAttribute` are typed only this way (1,993 of 2,186), for example `SportsManager` → `Manager` → `Position`.
- `domain` and `domainSubclass`: what each argument of a relation must be. A relation inherits these from its `subrelation` parents for argument positions it doesn't type itself.
- `range` and `rangeSubclass`: what a function term denotes, so "the front of my car" is known to be a `SelfConnectedObject` and fits `orientation`'s first argument.

**Ranking**

Readings are scored, and the best comes first.
- Raise the score: matched template words, known terms, and arguments that fit the relation's `domain`/`domainSubclass` according to the instance/subclass hierarchy.
- Lower the score: new symbols and domain mismatches.
- A reading's score goes up by 1 for each argument that fits its type and down by 1 for each that is known not to fit.
- When several relations share one wording (`part`, `temporalPart` and `graphPart` all print "%1 is %n a part of %2"), argument types decide first. On a tie, the relation named by the template's `&%` linked word wins (`&%part` → `part`). The others stay available as alternatives with `-n`.
- Matching allows agreement variants: "I want" matches the template's "wants", "am"/"are" match "is", and "don't"/"does not" match "doesn't".

## Unit tests: run-tests.sh

Every Java class has a JUnit 4 test class, `test/englishtokif/CLASSTest.java`, with a test
for each option of the class's command line (for `Main`, each command and the main
options of `translate`). Run them all with

```
./run-tests.sh                # all 29 test classes
./run-tests.sh Parser Main    # only these classes' tests
```

The script compiles the program and the tests, runs them, prints a line for each test
(PASS or FAIL, with its time), a table of passes and failures per test class, the details
of each failure and the totals, and writes the report to `build/test-report.txt`. Its exit
status is 0 when every test passed. A class of `src/englishtokif` with no test class is
reported as missing.

The tests need a JDK (17 or later), `python3`, and the project's `sumo.grammar`. JUnit
(`lib/junit-4.13.2.jar`, `lib/hamcrest-core-1.3.jar`) comes with the project, and is
downloaded from Maven Central if it is missing. No sigma-rs, Vampire, language model or
Anthropic API key is needed: the tests use the mock programs in `tools/` (the tests never
read your own authorization or key: they use an empty NL2KIF home), and a model is a command that prints a
fixed reply (`--llm "command:echo John walks to a store."`). The fixtures are in
`test/data`: a tiny knowledge base (`tiny.kif`), a few WordNet mapping lines, a candidate
wording, a chat knowledge base, a Vampire answer and a small test file. The tests that need a
grammar recording its SUMO files build one from `tiny.kif` in a temporary folder.
`test/englishtokif/Cli.java` runs a class's `main` (in the test's own process, or in a new
one for commands that end the process) and captures what it prints.

## Developer's manual: doc/

`doc/main.pdf` is the developer's manual: the architecture with UML class diagrams, the
grammar and its state transition graph, the parsing and question-answering algorithms with
UML timing diagrams, the API in enough detail to use NL2KIF as a component, embedding
examples, and an appendix on the Rust version (nl2kif-rs). Its LaTeX sources are beside it:
`make -C doc` rebuilds the PDF with pdfLaTeX; `doc/README.md` lists the files.

## Files

Every Java class has its own command line, for use as a utility and for testing.
`java -cp build englishtokif.CLASS -h` prints it; for example

```
java -cp build englishtokif.Parser -p sumo.grammar "John, a carpenter, fixed the table."
java -cp build englishtokif.Tokenizer -h
```

The source is documented with Javadoc: each class says what it is for, its major methods
and the classes it works with, and `src/englishtokif/package-info.java` describes the
package as a whole (`javadoc -d doc -package src/englishtokif/*.java` makes the HTML).

| File | Contents |
|---|---|
| `KifReader` | An S-expression reader that handles comments and multi-line strings. It collects top-level format, termFormat, instance, subclass, domain and domainSubclass statements. |
| `Template` | Compiles one format string (`%1…`, `%n`, `%n{}`, `%p{}`, `&%`, and suffixes such as `want%p{s}`). |
| `Taxonomy` | The instance and subclass closure, plus argument-type checking. |
| `WordNet` | Loads the WordNet-SUMO mappings, sense frequencies, verb frames, irregular forms, stopwords and first names. |
| `Grammar` | The state transition graph, the lexicon and the taxonomy. It saves and loads a tab-separated text file. Terms with no termFormat get a phrase from their name (`PositionalAttribute` → "positional attribute"). |
| `Parser` | The sentence grammar, noun phrases, scope and ranking. |
| `Main` | Command line. |
| `data/english_format.kif` | SigmaKEE's English templates and termFormats, as first supplied. The same file is in the SUMO repository, so a build from the repository needs nothing from `data/` except the three files below. |
| `data/extra-formats.kif` | Second wordings written for this translator, which are easier to type as input than the english_format.kif ones: "my wheel is on a table" (english_format: "is On to a table"), "I have a book" and "some man owns a car" (`possesses`), "I am located here". |
| `data/tense.kif` | Declares `Now` (an instance of `TimeInterval`) for `--tense now`. |
| `data/extra-terms.kif` | "car" and "automobile" for `Automobile`, which is defined in the mid-level ontology rather than Merge.kif. |
| `data/example.kif` | The `part` template and the names MyWheel and MyCar. |
| `Progress` | Spinners and the verbosity levels. |
| `Chat`, `Questions` | Chat mode: asserting statements, background contradiction checks, and questions turned into conjectures. |
| `Transcript` | The permanent transcript of `translate` and the questions after each translation. |
| `start.sh` | Sets up dependencies (JDK check, compile, grammar, Ollama and its model, sigma-rs and its SUMO database) and starts the translator. |
| `TestStatus`, `StatusPage`, `KifCompare` | The `status` command: runs the test problems, judges and explains each result, and writes the HTML page. `KifCompare` compares formulas up to renaming and reordering. |
| `tests/nl2kif-tests.txt` | The test problems: 80 sentences in 9 categories, with expected translations. |
| `SigmaRs` | Runs sigma-rs's `sumo validate` and `sumo audit` (with a temporary `.kif.tq` bundle) and reads their reports. |
| `tools/mock_sigma.py` | A stand-in for sigma-rs's `sumo`, for testing. |
| `Simplifier` | Sends sentences the parser can't read to a local LLM, checks each rewrite with the parser, and feeds the problems back. |
| `LlmClient` | Talks to Ollama, an OpenAI-compatible server, a local command, or Frontier model LLM. |
| `Frontier` | the Frontier model LLM: the user's authorization, the API key, the token budget and its notices, and the switch to the local model at 95%. |
| `tools/mock_frontier_server.py` | A stand-in for the provider's Messages API, with made-up rate limit headers, for testing. |
| `Json` | Minimal JSON quoting and parsing for the LLM servers. |
| `data/simplify-prompt.txt` | The instructions and examples given to the LLM. |
| `tools/mock_llm_server.py` | A stand-in LLM server for testing. |
| `NamedEntities` | Word lists for recognizing names: titles, company suffixes, place words, connectives ("Bank of Ireland"), and given names missing from the first-name list. |
| `ProcessTypes` | Loads a ProcessTypes spreadsheet and finds the rows that govern a process. |
| `data/ProcessTypes.csv` | The completed ProcessTypes spreadsheet: 2,501 rows for 1,629 processes. The default for `--process-types`. |
| `data/PrepositionRules.csv` | The general preposition rules the translator applies to phrases a row does not name. |
| `doc/` | The developer's manual: `main.pdf`, and its LaTeX sources (`main.tex`, `sections/`, `figures/`; `make -C doc`). |
| `run-tests.sh`, `test/` | The unit tests (see "Unit tests" above): a JUnit test class per class, their support code, and their data. |
| `lib/` | JUnit 4.13.2 and Hamcrest 1.3, for the unit tests (Eclipse Public License 1.0 and BSD licenses). |

## Limits

- Variables are named from the English noun ("a car" → `?C`), with a number added when a name repeats.
- Plural agreement is accepted, not checked: "every men" also parses.
- An adverb before the verb is moved only when it ends in -ly and is a manner adverb ("only", "really", "probably" and the like are not moved).
- The self-test over the full grammar renders every relation template (2,312 sentences) and parses it back:
  - 2,268 come back exactly.
  - 40 print the same English as another relation.
  - 9 are also renderings of a different template that ranks higher with the self-test's deliberately type-blind filler words: "crater is a leech" is both the copula and `albumType` "%1 is a %2".
  - 5 fail. All are nonsense sentences such as "crater is between leech and connective tissue slack", where WordNet's extra senses push the expected reading out of the top 50 alternatives.
- WordNet's frequencies sometimes favour a very general term. The two most frequent senses of "give" map only to `Process+`. Without a ProcessTypes sheet, "Mary gave John a book" gives an instance of `Process` with `destination` John; with the sheet, `Process` takes no recipient and `Giving` is chosen.
- The sheet restricts senses of the process, not of the nouns. When it rules out the usual sense of a noun, a rarer one that fits can still be used: "The dog walks" rejects `Walking` for a `DomesticDog` (and logs it), then accepts WordNet's sense of "dog" as a person. Likewise "John eats a rock" falls back to WordNet's "eat" = to worry (`IntentionalPsychologicalProcess`, whose row takes any `Object`). The adjective mappings are similarly coarse in places: "big" → `SubjectiveWeakPositiveAttribute`.
- Relative clauses ("a woman who reads") are not supported. Neither are perfect tenses ("has walked").
- Participles come first: after a form of "be", a word ending in -ing that is also a verb is read as a progressive. So "the movie was interesting" becomes an event rather than an adjective.
- Non-English templates and termFormats (Chinese, Japanese and others in domainEnglishFormat.kif and Translations/) are ignored.
- Slots that take a whole sentence (`believes`, `knows` with a formula, `holdsDuring`) only accept terms. "I believe that my wheel is on my car" does not parse yet.
- Function templates are matched as written, so "2th element of my list" works but "the 2th element of my list" does not.
- Agreement is accepted, not checked: "I wants" also parses.
- Noun-phrase coordination ("a book and a pen are on the table") and pronoun anaphora ("it") are not handled yet. "the X" does refer back.
- A template without `%n`, `%n{}` or `%p{}` has no negated form, so it can't be negated.
