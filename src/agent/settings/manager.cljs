(ns agent.settings.manager
  "Two-scope settings."
  (:require [agent.utils.home :as home]
            [agent.trust :as trust]
            [agent.utils.shell-grant :as shell-grant]
            ["node:path" :as path]
            ["node:fs" :as fs]
            [agent.debug :as d]
            [agent.utils.validation :as v]
            [clojure.string :as str]))

(def defaults
  {:model          "claude-sonnet-5-5"
   :provider       "anthropic"
   :thinking       "off"
   :compaction     {:enabled true :threshold 0.85}
   ;; Retry on transient provider errors (429, 503, "high load").
   ;; :max-retries is the number of RETRIES (not total attempts). With 5
   ;; retries the AI SDK makes up to 6 attempts with exponential backoff
   ;; starting at 2s. The AI SDK also respects retry-after / retry-after-ms
   ;; headers from the provider if present.
   :retry          {:enabled true :max-retries 5}
   ;; Per-prompt cap on agentic tool-call → response cycles. Reaching
   ;; this stops the AI SDK loop mid-task; bump it for projects where
   ;; the agent legitimately needs more iterations.
   ;; Skill descriptions are listed in the system prompt on EVERY request, so
   ;; one chatty pack can spend thousands of tokens per turn before the model
   ;; has read a word of the task. Cap each; the spec's own ceiling is 1024 and
   ;; a description that needs more than this is not doing its job. Same shape
   ;; as mcp.max-description-length.
   :skills         {:max-description-length 500}
   :max-steps      100
   ;; Blocks of `max-steps` a run can earn past the first, each only on outside
   ;; evidence of progress (model_roles/features/progress). Needs :step-cap-report,
   ;; which is the handoff between blocks. 0 stops at the cap. Top-level runs
   ;; only; subagents never extend.
   :max-extensions 3
   ;; When the step cap fires, spend ONE more tool-less call asking the model
   ;; to report what it found or changed, instead of ending in silence. The
   ;; work stops there unless :max-extensions grants another block. Subagent
   ;; children inherit it, so a capped child returns a report rather than
   ;; mid-work text.
   :step-cap-report true
   ;; A turn that ends with no text and no tool call gets ONE follow-up asking
   ;; the model to continue, instead of ending in silence. Off for benchmarks
   ;; that count every call.
   :empty-turn-nudge true
   ;; Anthropic refuses an org-level key (one not scoped to a workspace)
   ;; without an anthropic-workspace-id header. The id to send, for the
   ;; built-in anthropic provider and claude-native; ANTHROPIC_WORKSPACE_ID
   ;; overrides, `/login anthropic` can save one. nil: key is workspace-scoped.
   :anthropic-workspace-id nil
   ;; Session logs compress to about 13% of their size (0.82MB -> 0.11MB in 2ms,
   ;; measured), so an old sessions directory is mostly air. Off by default:
   ;; archive-after-days 0 means never, and any positive number compresses
   ;; sessions untouched for that long to `<id>.jsonl.zstd` at startup. Reading,
   ;; listing and resuming all handle either shape — a resumed archive is
   ;; restored to plain JSONL before anything appends to it.
   :sessions       {:archive-after-days 0}
   ;; Sampling temperature. nyma sent NONE until now, so every request ran at
   ;; whatever the provider defaulted to — typically 0.7-1.0. Measured cost of
   ;; that: re-running five tasks three times each gave pass^3 0% against
   ;; pass@3 60%, with one task recorded as timeout, error and pass at runtimes
   ;; from 183s to 1149s. Low, not zero: temperature 0 does not buy determinism
   ;; anyway (nondeterminism at 0 comes from batch-size-dependent reduction
   ;; kernels, not sampling), and coding still needs some latitude.
   ;; small-model model-profiles override this per model.
   :temperature    0.2
   ;; `max-output-tokens` caps OUTPUT tokens per response. Unset, a response
   ;; gets the model's own limit, or 8000 for an unknown model (agent.loop). A
   ;; flat 8000 for everyone cut off models whose thinking shares that budget.
   ;; Set a lower one if a model rambles instead of acting.
   ;; Traced failure: on rust/decimal the model produced 70,565 characters of
   ;; prose hand-simulating the arithmetic digit by digit — "For i=2: product =
   ;; 0 * 10^18 + 0 = 0" — and was cut off mid-loop having never called a tool.
   ;; 7/7 runs of that task ended `never modified the stub`.
   :steering-mode  "one-at-a-time"
   :follow-up-mode "one-at-a-time"
   :transport              "auto"
   ;; "collapsed" (one line per tool call, ctrl+o expands the last one) or
   ;; "expanded" (every finished call shows its output). The line cap applies
   ;; to the expanded body; the rest is summarised as "… N more lines".
   :tool-display           "collapsed"
   :tool-display-max-lines 40
   ;; How much a session opens with. "card" is what nyma has always printed:
   ;; version + path, then git state, loaded resources, the standing prompt's
   ;; token cost and the repo-map size. "header" is the first line only — pi's
   ;; `quietStartup: "header"` — and skips the card's three git shell-outs
   ;; rather than computing them and dropping them. "silent" prints nothing,
   ;; including the resume banner. An unknown value warns and shows the card.
   :startup                "card"
   ;; Inert since the Ink UI went (see inert-keys); kept so an old file merges.
   :scrollback-mode        true
   ;; left/right-segments name built-in status-line segments in render order;
   ;; unset keeps the four that have always been shown. `poll-git` drives the
   ;; `git` and `path` segments — porcelain is an execSync, so it runs on an
   ;; interval and never on the render path.
   ;; `glyphs`: "unicode" (default), "nerd" (needs a Nerd Font) or "ascii".
   :status-line            {:glyphs "unicode"
                            :left-segments nil
                            :right-segments nil
                            :poll-git true
                            :poll-git-interval-ms 5000}
   ;; Where pickers, prompts and info overlays are placed. `anchor` accepts any
   ;; of pi-tui's nine values — center, top-left, top-center, top-right,
   ;; left-center, right-center, bottom-left, bottom-center, bottom-right —
   ;; and anything else falls back to the default rather than reaching pi-tui.
   ;; `width` and `max-height` take a column/row count or an "N%" string.
   ;;
   ;; Bottom by default so a permission prompt does not cover the transcript
   ;; the user is reading to answer it. See agent.ui.overlay-host.
   ;; `timestamps`: the `in 12s • 14:05` line under each reply — "24h", "12h"
   ;; or "off".
   :ui                     {:timestamps "24h"
                            :overlay {:anchor     "bottom-center"
                                      :width      "100%"
                                      :min-width  40
                                      :max-height "70%"}}
   ;; A role may carry a permission :policy mapping a tool CATEGORY
   ;; (exec|write|read|network) → allow|ask|deny. This is the permission-MODE
   ;; axis (modes-as-roles): /mode switches the active role; the gate asks/denies
   ;; per the policy. :default asks before writes/shell/network (the safe Claude
   ;; default); accept-edits auto-approves edits; full-auto allows everything.
   ;;
   ;; Every :allowed-tools list below carries `retrieve_result` because every
   ;; one of them allows `read`, and any capped tool result can hand the model a
   ;; truncation handle. A role that allowed the tool but not the recall would
   ;; leave the model holding an id it cannot spend. `:roles` is a per-key
   ;; section (`merge-policies`): a user who defines one custom role keeps
   ;; every built-in below; a user role of the SAME name replaces that one
   ;; role whole, so a custom `plan` still has to carry its own tool list.
   ;; "other" is the category `categorize-tool` gives a tool that declares no
   ;; :safety — every MCP tool, and any extension tool that says nothing about
   ;; itself. An absent mapping means the gate ALLOWS, so leaving it out let a
   ;; tool that edits files walk past the mode whose entire purpose is to ask
   ;; first. It is named in every mode now, because the failure mode of this
   ;; table is silence.
   ;;
   ;; A role may also carry an optional `:fallback` — a vector of
   ;; `{:provider :model}` tried in order when the primary is UNREACHABLE
   ;; (refused, timed out, 5xx, overloaded, or a local server that lists a
   ;; model it cannot load). No chain ships by default on purpose: answering
   ;; from a model the user never chose is worse than failing, so this is
   ;; opt-in. `agent.providers.fallback` decides what qualifies and
   ;; deliberately excludes request-shaped failures — a 401 or a prompt that
   ;; does not fit fails the same way on the next model, and falling back
   ;; would bury the thing that needs fixing. The switch is announced once in
   ;; the transcript. Example:
   ;;   {:roles {:default {:provider "omlx" :model "qwen3.6-35b"
   ;;                      :fallback [{:provider "anthropic"
   ;;                                  :model "claude-sonnet-5"}]}}}
   :roles {:default {:provider "anthropic" :model "claude-sonnet-5-5"
                     :policy {"write" "ask" "exec" "ask" "network" "ask"
                              "other" "ask"}}
           :fast    {:provider "anthropic" :model "claude-haiku-4-5"}
           :deep    {:provider "anthropic" :model "claude-opus-5-5"}
           ;; Permission-mode roles (model-less → preserve the active model).
           ;; accept-edits waives the prompt for a KNOWN write; it does not
           ;; waive it for a tool that never said what it does.
           :accept-edits {:policy {"write" "allow" "exec" "ask" "network" "ask"
                                   "other" "ask"}}
           ;; full-auto must name it too, or a headless run dead-ends on a
           ;; prompt it cannot show.
           :full-auto    {:policy {"read" "allow" "write" "allow" "exec" "allow"
                                   "network" "allow" "other" "allow"}}
           ;; Stronger reviewer for the `advisor` tool / `/advisor` cmd.
           ;; Falls back to :deep, then current model, if unset by user.
           :advisor {:provider "anthropic" :model "claude-opus-5-5"}
           :plan    {:provider "anthropic" :model "claude-opus-5-5"
                     :allowed-tools ["read" "glob" "grep" "ls" "think" "web_search" "web_fetch" "retrieve_result"]
                     :permissions {"write" "deny" "edit" "deny" "bash" "deny"}}
           :commit  {:provider "anthropic" :model "claude-sonnet-5-5"
                     :allowed-tools ["read" "bash" "glob" "grep" "edit" "write" "retrieve_result"]}
           ;; `lead` (delegation-only primary, `/role lead`) is NOT here on
           ;; purpose: the model_roles extension owns it, prompt and all, in
           ;; its `default-roles` — one place, like `escalate`. A copy here
           ;; would shadow the extension's on merge and drift from its prompt.
           ;; --- Subagent roles (used by the `subagent` tool) ---
           ;; Read-only by default: the evidence boundary for coding agents
           ;; is single-threaded edits + isolated read-only exploration.
           ;; A subagent role is just a role with :description + :system-prompt.
           :scout      {:provider "anthropic" :model "claude-haiku-4-5"
                        :allowed-tools ["read" "glob" "grep" "ls" "retrieve_result"]
                        :description "Fast read-only codebase recon. Returns a compressed map/summary."
                        :system-prompt "You are a scout. Investigate the codebase read-only and return a compressed, structured summary (files, symbols, where things live). Do not propose edits."}
           :planner    {:provider "anthropic" :model "claude-opus-5-5"
                        :allowed-tools ["read" "glob" "grep" "ls" "web_search" "web_fetch" "retrieve_result"]
                        :description "Read-only implementation planner. Returns a numbered plan."
                        :system-prompt "You are a planner. Analyze read-only and return a detailed numbered plan under a 'Plan:' header. Do not modify files."}
           :reviewer   {:provider "anthropic" :model "claude-sonnet-5-5"
                        :allowed-tools ["read" "glob" "grep" "ls" "retrieve_result"]
                        :description "Read-only code reviewer. Returns findings, one per line."
                        :system-prompt "You are a reviewer. Examine the code read-only and return concise findings (path:line — problem — fix). Do not modify files."}
           :researcher {:provider "anthropic" :model "claude-sonnet-5-5"
                        :allowed-tools ["read" "web_search" "web_fetch" "retrieve_result"]
                        :description "Web/docs research. Returns sourced findings."
                        :system-prompt "You are a researcher. Gather information from docs/web and return a sourced summary with URLs. Do not modify files."}
           ;; Editing subagent — DISABLED by default. Editing subagents
           ;; fragment shared state; prefer keeping edits on the single
           ;; main thread. Enable per-call only when truly independent.
           :worker     {:provider "anthropic" :model "claude-sonnet-5-5"
                        :allowed-tools ["read" "glob" "grep" "ls" "edit" "write" "bash" "retrieve_result"]
                        :enabled false
                        :description "Implementation worker with edit tools (opt-in)."
                        :system-prompt "You are a worker. Implement the delegated task and return a concise summary of changes (files touched, what changed)."}}
   ;; Subagent extension knobs.
   :subagent       {:async-by-default false}
   ;; Native plan-mode knobs.
   ;;  :auto-approve  — skip the approval gate (non-interactive / autonomous).
   ;;  :planner-role  — role whose model is used for PLANNING turns
   ;;                   ("opusplan": plan with the strong model, execute with the
   ;;                   selected one). Default :advisor (the strong-model knob,
   ;;                   shared with the advisor tool). Set to :plan to use the
   ;;                   :plan role's own model, or false to disable the switch.
   :plan-mode      {:auto-approve false :planner-role :advisor}
   ;; Extensions switched off by namespace: {"headroom" false}. Builtin or
   ;; user, either scope; `/extensions disable <ns>` writes it. Merged PER KEY
   ;; across global and project (see `:get`), unlike the top-level replace.
   :extensions     {}
   ;; Project-context files read into the system prompt at session start,
   ;; in order of preference: at each directory level the FIRST name that
   ;; exists wins, so a repo carrying both injects AGENTS.md only.
   :context-files  ["AGENTS.md" "CLAUDE.md"]})

(defn detect-duplicate-keys
  "Scan a JSON source string for duplicate keys inside the same
   object. JSON.parse silently keeps the LAST value when a key is
   repeated, so a typo like
       { \"theme\": \"dark\", \"theme\": \"light\" }
   quietly discards the first entry. This scanner reports every
   duplicate as a :settings/duplicate-key validation warning before
   the caller hands the text to JSON.parse.

   Inspired by cc-kit's packages/ui/src/keybindings/validate.ts:239-285.

   Implementation notes:
     - Uses a small character-by-character scan instead of a full
       JSON parser so we can track the current object-depth scope.
     - Strings are skipped including their escape sequences so `\"{\"`
       inside a value isn't mistaken for an object boundary.
     - Returns a vector of validation issues (see agent.utils.validation).
       Empty vector when the text is clean."
  [source]
  (if-not (string? source)
    []
    (let [len            (count source)
          ;; Stack of per-object key sets. Each element is a transient set.
          stack          (volatile! (list))
          issues         (volatile! [])
          in-string?     (volatile! false)
          escape-next?   (volatile! false)
          current-key    (volatile! nil)
          key-start      (volatile! -1)]
      (loop [i 0]
        (if (>= i len)
          @issues
          (let [ch (.charAt source i)]
            (cond
              ;; Currently inside a string literal.
              @in-string?
              (cond
                @escape-next?
                (do (vreset! escape-next? false) (recur (inc i)))

                (= ch "\\")
                (do (vreset! escape-next? true) (recur (inc i)))

                (= ch "\"")
                (do
                  (vreset! in-string? false)
                  ;; If we were capturing a key, flush it.
                  (when (not (neg? @key-start))
                    (vreset! current-key (subs source (inc @key-start) i))
                    (vreset! key-start -1))
                  (recur (inc i)))

                :else
                (recur (inc i)))

              ;; String opening.
              (= ch "\"")
              (do
                (vreset! in-string? true)
                ;; A string that appears where a key is expected — we
                ;; track it as a potential key until we see ':'.
                (vreset! key-start i)
                (recur (inc i)))

              ;; Object open.
              (= ch "{")
              (do
                (vswap! stack conj (volatile! #{}))
                (recur (inc i)))

              ;; Object close.
              (= ch "}")
              (do
                (vswap! stack rest)
                (vreset! current-key nil)
                (recur (inc i)))

              ;; Colon — the preceding string was indeed a key.
              (= ch ":")
              (do
                (when (and @current-key (seq @stack))
                  (let [scope (first @stack)]
                    (if (contains? @scope @current-key)
                      (vswap! issues conj
                              (v/warning :settings/duplicate-key
                                         (str "Key \"" @current-key
                                              "\" appears more than once in the same object")
                                         {:path [@current-key]
                                          :suggestion "JSON.parse silently keeps the LAST value — remove the duplicate entry."}))
                      (vswap! scope conj @current-key))))
                (vreset! current-key nil)
                (recur (inc i)))

              ;; Comma resets the key so the next string isn't
              ;; mistaken for the previous key reused.
              (= ch ",")
              (do (vreset! current-key nil) (recur (inc i)))

              :else
              (recur (inc i))))))
      @issues)))

(defn camel->kebab
  "Pure: convert a camelCase string to kebab-case. Leaves already-
   kebab-case strings unchanged. Used to normalize JSON setting keys
   so users can write either style — JSON convention is camelCase,
   CLJS convention is kebab-case, and we accept both to match docs
   that mentioned \"scrollbackMode\" historically.

   Exported for testing."
  [s]
  (when (string? s)
    (.toLowerCase (.replace s (js/RegExp. "([a-z0-9])([A-Z])" "g") "$1-$2"))))

;; Maps whose KEYS are data (identifiers, ids) rather than config names.
;; Normalizing these corrupts them — see normalize-keys.
(def ^:private data-keyed-maps #{"model-profiles" "model-routing" "projects" "pricing"})

(defn- normalize-values
  "Normalize the VALUES of a data-keyed map, leaving its keys untouched."
  [v]
  (if (object? v)
    (let [out #js {}]
      (doseq [k (js/Object.keys v)]
        (aset out k (normalize-keys (aget v k))))
      out)
    v))

(defn normalize-keys
  "Pure: walk a JS value and rewrite every string key from camelCase to
   kebab-case. Nested objects and array elements are normalized
   recursively. Primitives (number, boolean, string, null) and any
   non-plain-object (function, Date, Map, Set, class instance) pass
   through as-is. squint's `object?` is strict: it's true only for
   plain `{}` objects, so arrays fall through the array branch below.

   Some maps are keyed by DATA, not by config names, and rewriting those
   destroys them: a model id is not camelCase to be tidied. `model-profiles`
   is keyed by \"<provider>/<model-id>\", and normalization turned
   \"omlx/Qwen3.6-35B-A3B-OptiQ-4bit\" into
   \"omlx/qwen3.6-35-b-a3-b-opti-q-4bit\", which no lookup could ever match —
   so every per-model profile silently did nothing. Their VALUES are still
   normalized, so editStrategy → edit-strategy keeps working.

   Exported for testing."
  [v]
  (cond
    (nil? v)      v
    (array? v)    (.map v normalize-keys)
    (object? v)   (let [out #js {}]
                    (doseq [k (js/Object.keys v)]
                      (let [nk (camel->kebab k)
                            raw (aget v k)
                            nv  (if (contains? data-keyed-maps nk)
                                  (normalize-values raw)
                                  (normalize-keys raw))]
                        (aset out nk nv)))
                    out)
    :else         v))

(defn- load-json
  "Read, duplicate-key-scan, parse, and normalize a settings JSON file.
   Every camelCase key is rewritten to kebab-case so the CLJS code
   (which reads `(:scrollback-mode m)` → `get(m, \"scrollback-mode\")`)
   sees both styles. Any duplicate-key warnings are sent through
   `d/warn`. Returns nil when the file is missing or unparseable."
  [file-path]
  (when (fs/existsSync file-path)
    (let [text   (fs/readFileSync file-path "utf8")
          issues (detect-duplicate-keys text)]
      (when (seq issues)
        (d/warn "settings" (str "Duplicate keys in " file-path)
                {:count (count issues)
                 :details (mapv v/format-issue issues)}))
      (try
        (normalize-keys (js/JSON.parse text))
        (catch :default e
          (d/warn "settings" (str "Failed to parse " file-path ": " (.-message e)))
          nil)))))

(defn read-for-write
  "A settings file's contents for a read-modify-write: {} when it is missing
   or blank, the parsed map when it is valid, and a THROWN error when it
   exists but does not parse.

   Writers merged into the in-memory copy, which `load-json` leaves nil for a
   file it cannot parse — so one trailing comma in ~/.nyma/settings.json, then
   any `/model` or `/theme` save, replaced the whole file with the one key
   being saved. Refusing is the only answer that cannot lose data; the error
   names the file so the user can fix it. Same rule as
   utils/credentials `read-for-write`."
  [file-path]
  (if-not (fs/existsSync file-path)
    {}
    (let [text (fs/readFileSync file-path "utf8")]
      (if (str/blank? text)
        {}
        (try
          (normalize-keys (js/JSON.parse text))
          (catch :default e
            (throw (js/Error. (str "Not saving to " file-path ": it does not parse ("
                                   (.-message e) "). Fix or remove it, then retry.")))))))))

(defn- save-json
  "Write `data` as JSON, atomically: a temp file in the same directory, then
   rename — so a crash or a full disk leaves the old file, never half a file."
  [file-path data]
  ;; Through a symlink to its target: renaming over the link itself replaced a
  ;; dotfiles-managed settings.json with a plain file, cutting it loose.
  (let [file-path (try (fs/realpathSync file-path) (catch :default _ file-path))
        dir (path/dirname file-path)
        tmp (str file-path ".tmp-" (.-pid js/process))]
    (when-not (fs/existsSync dir)
      (fs/mkdirSync dir #js {:recursive true}))
    (fs/writeFileSync tmp (js/JSON.stringify (clj->js data) nil 2))
    (fs/renameSync tmp file-path)))

(def inert-keys
  "Settings keys that are parsed and read by NOTHING, with the reason.

   Six shipped this way. Two were never built; four were live before `acee030`
   and were deleted with the Ink UI, leaving the key, the README entry and — for
   scrollback — a doc comment pointing at two files that no longer exist. A user
   who sets one gets exactly the silence they would get from a typo.
   `tool-display` and `tool-display-max-lines` have since been revived by the
   expandable tool view (interactive.cljs reads them), so three remain.

   This is the production copy, and `test/settings_reader_lint.test.cljs` READS
   it rather than keeping its own — the lints that mirror the thing they guard
   are the ones that go stale."
  {"steering-mode"          "never implemented; steers are injected all-at-once"
   "follow-up-mode"         "never implemented; the follow-up queue is already one-at-a-time"
   "scrollback-mode"        "removed with the Ink UI; there is no pager"})

(defn inert-in
  "Keys of `user-settings` that are known to do nothing, sorted. Pure."
  [user-settings]
  (->> (keys (or user-settings {}))
       (map str)
       (filter inert-keys)
       sort
       vec))

(defn inert-warning
  "One-line-per-key warning for `user-settings`, or nil when there is nothing to
   say. Pure so it can be tested without a filesystem."
  [user-settings]
  (when-let [ks (seq (inert-in user-settings))]
    (str "settings: " (count ks) " key(s) in your settings file have no effect:\n"
         (->> ks
              (map (fn [k] (str "  " k " — " (get inert-keys k))))
              (str/join "\n")))))

(defn manifest-defaults
  "extension.json `settings` (a JS object: section → {key → default}) as
   {section {key default}} with kebab-case keys, the form `:get` merges.
   Pure. A section whose value is not an object is ignored."
  [js-settings]
  (if (object? js-settings)
    (reduce (fn [m section]
              (let [v (aget js-settings section)]
                (if (object? v)
                  (assoc m (camel->kebab section)
                         (reduce (fn [sm k] (assoc sm (camel->kebab k) (aget v k)))
                                 {} (js/Object.keys v)))
                  m)))
            {} (js/Object.keys js-settings))
    {}))

;; ── Merge policy ─────────────────────────────────────────────
;; Settings layer as defaults < global < project < overrides. A section not
;; listed here is REPLACED whole by the last layer that has it (a project's
;; `compaction` map is the compaction config). The sections here merge PER
;; KEY across layers instead: a project that disables one extension must not
;; re-enable everything the global file switched off, and a user who writes
;; one custom role must not lose the twelve built-in ones — which is what the
;; whole-section rule silently did to `:roles` until 2026-09-23. A user entry
;; of the same key still replaces that entry whole (a custom `plan` carries its
;; own tool list). Extension-declared defaults merge per section under all of
;; this; see `:get`.
(def per-key-sections [:extensions :roles])

;; ── Settings-source pinning ──────────────────────────────────
;; A checked-out repository's `.nyma/settings.json` is untrusted input: a
;; malicious or merely careless project must not be able to widen what the
;; agent may do on the machine that opened it. Keys that grant permission are
;; honoured only from the user's own file (`~/.nyma/settings.json`) or the CLI;
;; from a project file they are dropped with a warning. Narrowing (deny, ask)
;; from a project is fine and kept. Same rule as Claude Code's settings-source
;; pinning for sandbox and allowlists.
(def ^:private widening-decisions #{"allow" "allow_always_project"})

(defn strip-project-widening
  "`project` settings with permission-widening entries removed. Returns
   [stripped warnings]. Pure."
  [project]
  (if-not (map? project)
    [project []]
    (let [warns (atom [])
          drop! (fn [what] (swap! warns conj what))
          roles (:roles project)
          roles* (when (map? roles)
                   (into {}
                         (map (fn [[rname cfg]]
                                (if-not (map? cfg)
                                  [rname cfg]
                                  (let [scrub (fn [m label]
                                                (when (map? m)
                                                  (into {} (remove (fn [[k v]]
                                                                     (when (contains? widening-decisions (str v))
                                                                       (drop! (str "roles." (name rname) "." label "." (name k) " = " v))
                                                                       true))
                                                                   m))))
                                        cfg (cond-> cfg
                                              (:policy cfg)      (assoc :policy (scrub (:policy cfg) "policy"))
                                              (:permissions cfg) (assoc :permissions (scrub (:permissions cfg) "permissions")))]
                                    [rname cfg])))
                              roles)))
          perms (:permissions project)
          perms* (when (and (map? perms) (contains? perms :allow))
                   (drop! "permissions.allow")
                   (dissoc perms :allow))
          out (cond-> project
                (contains? project :permission-mode)
                (as-> p (do (drop! (str "permission-mode = " (:permission-mode p))) (dissoc p :permission-mode)))
                roles* (assoc :roles roles*)
                perms* (assoc :permissions perms*))]
      [out @warns])))

(defn- load-project-json
  "`load-json` for the project file, with permission-widening keys stripped
   and named in one warning."
  [path]
  ;; trust/strip-settings: command-bearing keys (verify.cmd, hooks, lsp
  ;; commands, agent commands) apply only in a trusted folder.
  (let [[stripped warns] (strip-project-widening (trust/strip-settings (load-json path)))]
    (when (seq warns)
      (d/warn "settings" (str path " may not widen permissions; ignored: " (str/join ", " warns)
                              " — set these in ~/.nyma/settings.json or on the command line")))
    stripped))

(defn- update-project-grants!
  "Read-modify-write permissions.projects.<cwd>.<k> in the user's file with
   `f` (vector → vector), then reload the in-memory copy."
  [global-path global-settings k f]
  (let [gs       (clj->js (read-for-write global-path))
        cwd      (js/process.cwd)
        perms    (or (.-permissions gs) #js {})
        projects (or (.-projects perms) #js {})
        mine     (js/Object.assign #js {} (or (aget projects cwd) #js {}))
        cur      (vec (js/Array.from (or (aget mine k) #js [])))]
    (aset mine k (clj->js (f cur)))
    (aset projects cwd mine)
    (aset perms "projects" projects)
    (aset gs "permissions" perms)
    (save-json global-path gs)
    (reset! global-settings (load-json global-path))))

(defn create-settings-manager
  "Two-scope settings: global + project. Project overrides global.
   Supports :reload to re-read files from disk without restarting.
   Accepts an optional opts map:
     :global-path  — override the global settings file path (default: ~/.nyma/settings.json)
     :project-path — override the project settings file path (default: .nyma/settings.json)"
  ([] (create-settings-manager {}))
  ([{:keys [global-path project-path]}]
   (let [global-path   (or global-path (path/join (home/dir) ".nyma" "settings.json"))
         project-path  (or project-path ".nyma/settings.json")
         ;; `project-path` is the literal relative ".nyma/settings.json", so
         ;; running nyma from the home directory makes it the SAME FILE as the
         ;; global one. Loading it a second time as the project layer meant the
         ;; user's own file was run through `strip-project-widening`: it warned
         ;; that their global settings may not widen permissions, degraded any
         ;; role that granted a tool, and — because `:save-project` writes the
         ;; stripped copy back — `/extensions disable <ns> --project` silently
         ;; erased `permission-mode` and the whole `permissions` block from it,
         ;; permanently. When the two are one file there is no project layer.
         same-file?    (let [resolve* (fn [p] (try (fs/realpathSync p)
                                                   (catch :default _e (path/resolve p))))]
                         (= (resolve* global-path) (resolve* project-path)))
         global-settings  (atom (load-json global-path))
         project-settings (atom (if same-file? {} (load-project-json project-path)))
         overrides        (atom {})
         ;; Defaults declared by extension manifests, registered by the loader
         ;; before activation. Merged per section under the user's values
         ;; (see `merge-policies`).
         ext-defaults     (atom {})]

     {:get (fn []
             (let [layers [defaults
                           (or @global-settings {})
                           (or @project-settings {})
                           @overrides]
                   merged (apply merge layers)
                   ;; Sections whose ENTRIES merge across layers instead of the
                   ;; whole section being replaced by the last layer that has it.
                   merged (reduce (fn [m k] (assoc m k (apply merge {} (map #(get % k) layers))))
                                  merged
                                  per-key-sections)]
               ;; Extension-declared defaults sit UNDER the user's values, per
               ;; section, so setting one key keeps the rest.
               (reduce (fn [m k] (assoc m k (merge (get @ext-defaults k) (get m k))))
                       merged
                       (keys @ext-defaults))))

      ;; {section {key default}} from an extension manifest. Late registration
      ;; is fine: `:get` reads the atom on every call.
      :register-defaults! (fn [m] (swap! ext-defaults #(merge-with merge % m)))
      :ext-defaults       (fn [] @ext-defaults)

      ;; Only what the USER actually wrote. `:get` merges `defaults` in, so it
      ;; always contains every key and cannot answer "did they set this?".
      ;; With a scope (:global / :project), that file's contents alone — for
      ;; a read-modify-write of one nested section before `:save-*`.
      :user-settings (fn [& [scope]]
                       (case scope
                         :global  (or @global-settings {})
                         :project (or @project-settings {})
                         (merge (or @global-settings {}) (or @project-settings {}))))

      :set-override (fn [k v]
                      (swap! overrides assoc k v))

      :apply-overrides (fn [m]
                         (swap! overrides merge m))

      :reload (fn []
                (reset! global-settings (load-json global-path))
                (reset! project-settings (if same-file? {} (load-project-json project-path))))

      ;; The in-memory map follows the file, so `:get` answers with what was
      ;; just written instead of waiting for a restart or `:reload`.
      ;; Merged into what is ON DISK (read-for-write), not the in-memory copy:
      ;; that copy is nil for an unparseable file, and stale after an edit
      ;; made outside nyma.
      :save-global (fn [settings]
                     (let [m (merge (read-for-write global-path) settings)]
                       (save-json global-path m)
                       (reset! global-settings m)))

      :save-project (fn [settings]
                      ;; Same file as the global one? Then this IS the global
                      ;; file, and writing the (empty) project layer over it
                      ;; would drop everything the user has in it.
                      ;; The project layer in memory is the permission-STRIPPED
                      ;; copy; writing it back deleted a committed file's
                      ;; `permissions` block. Merge into the raw file instead,
                      ;; then reload the stripped view.
                      (if same-file?
                        (let [m (merge (read-for-write global-path) settings)]
                          (save-json global-path m)
                          (reset! global-settings m))
                        (let [m (merge (read-for-write project-path) settings)]
                          (save-json project-path m)
                          (reset! project-settings (load-project-json project-path)))))

      :tool-allowed? (fn [tool-name]
                      ;; Union of the user's global allow-list and the user's
                      ;; per-PROJECT allow-list — both in ~/.nyma/settings.json.
                      ;; The project file's own `permissions.allow` is pinned
                      ;; out (`strip-project-widening`): a checked-out repo must
                      ;; not be able to pre-approve its own shell.
                       ;; Plus this run's overrides (`--settings`): the CLI is a
                       ;; trusted source too — see settings-source pinning.
                       (let [gs            @global-settings
                             global-allow  (or (some-> gs .-permissions .-allow) #js [])
                             project-allow (or (some-> gs .-permissions .-projects (aget (js/process.cwd)) .-allow) #js [])
                             run-allow     (or (get-in @overrides [:permissions :allow]) [])
                             all-allowed   (into #{} (concat (js/Array.from global-allow)
                                                             (js/Array.from project-allow)
                                                             run-allow))]
                         (contains? all-allowed tool-name)))

      ;; bash command PATTERNS granted with "Allow always" — in the USER's
      ;; file under permissions.projects.<cwd>.bash-allow, like tool grants,
      ;; where a checked-out repo cannot forge one.
      :bash-allowed? (fn [cmd]
                       (let [bases (some-> @global-settings .-permissions .-projects
                                           (aget (js/process.cwd)) (aget "bash-allow"))]
                         (boolean (some #(shell-grant/grant-matches? % cmd)
                                        (js/Array.from (or bases #js []))))))

      :append-bash-allow! (fn [base]
                            (update-project-grants! global-path global-settings "bash-allow"
                                                    (fn [cur] (if (some #{base} cur) cur (conj cur base)))))

      ;; Every grant this file holds for cwd, for /permissions.
      :grants (fn []
                (let [gs  @global-settings
                      prj (some-> gs .-permissions .-projects (aget (js/process.cwd)))]
                  {:global-tools  (vec (js/Array.from (or (some-> gs .-permissions .-allow) #js [])))
                   :project-tools (vec (js/Array.from (or (some-> prj .-allow) #js [])))
                   :bash          (vec (js/Array.from (or (some-> prj (aget "bash-allow")) #js [])))}))

      ;; Remove one grant for cwd (a tool name or a bash pattern). Returns
      ;; true when something was removed.
      :revoke-grant! (fn [entry]
                       (let [prj  (some-> @global-settings .-permissions .-projects (aget (js/process.cwd)))
                             had? (some #{entry} (concat (js/Array.from (or (some-> prj .-allow) #js []))
                                                         (js/Array.from (or (some-> prj (aget "bash-allow")) #js []))))]
                         (when had?
                           (doseq [k ["allow" "bash-allow"]]
                             (update-project-grants! global-path global-settings k
                                                     (fn [cur] (vec (remove #{entry} cur))))))
                         (boolean had?)))

      :append-allow-tool! (fn [tool-name]
                           ;; "Allow always for this project": recorded in the
                           ;; USER's file under permissions.projects.<cwd>.allow,
                           ;; not in .nyma/settings.json — the project file cannot
                           ;; grant, so a grant the user makes must live where a
                           ;; checked-out repo cannot forge it. Idempotent.
                            (let [gs       (clj->js (read-for-write global-path))
                                  cwd      (js/process.cwd)
                                  perms    (or (.-permissions gs) #js {})
                                  projects (or (.-projects perms) #js {})
                                  mine     (or (aget projects cwd) #js {})
                                  current  (if (.-allow mine) (js/Array.from (.-allow mine)) [])]
                              (when-not (contains? (into #{} current) tool-name)
                                (let [mine*     (doto (js/Object.assign #js {} mine)
                                                  (aset "allow" (clj->js (conj current tool-name))))
                                      projects* (doto (js/Object.assign #js {} projects)
                                                  (aset cwd mine*))
                                      perms*    (doto (js/Object.assign #js {} perms)
                                                  (aset "projects" projects*))
                                      updated   (doto (js/Object.assign #js {} gs)
                                                  (aset "permissions" perms*))]
                                  (save-json global-path updated)
                                  (reset! global-settings (load-json global-path))))))})))
