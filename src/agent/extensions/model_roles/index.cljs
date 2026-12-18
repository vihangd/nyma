(ns agent.extensions.model-roles
  "Model roles: named presets (default, fast, deep, plan, commit) that map
   to provider/model pairs. Switch with /role <name>."
  (:require [agent.providers.fallback :as fb]
            [clojure.string :as str]
            [agent.debug :as d]
            [agent.events :as events]
            [agent.utils.ui :as ui-util]
            [agent.extensions.model-roles.policy :as policy]
            [agent.extensions.model-roles.status-segment :as status-seg]
            [agent.extensions.model-roles.features.plan-mode :as plan-mode]
            [agent.extensions.model-roles.features.escalate :as escalate]
            [agent.extensions.model-roles.features.progress :as progress]
            [agent.extensions.model-roles.features.commit :as commit]
            [agent.extensions.model-roles.features.review :as review]
            [agent.extensions.model-roles.features.clarify :as clarify]))

;; Permission MODES are roles too (modes-as-roles): a role may carry a :policy
;; mapping a tool CATEGORY (exec|write|read|network — from categorize-tool, the
;; value arrives as data.category on permission_request) to a decision
;; allow|ask|deny. The gate resolves a per-tool :permissions entry first, then
;; the :policy by category. Roles without a :policy yield no decision (the gate
;; defaults to allow) — so switching a MODEL role (fast/deep/…) or a read-only
;; subagent role never silently denies. accept-edits/full-auto are model-LESS
;; so they preserve whatever model is active (on-resolve skips setModel).
(def default-roles
  {:default {:provider "anthropic" :model "claude-sonnet-5-5"
             :policy {"write" "ask" "exec" "ask" "network" "ask"}}
   :fast    {:provider "anthropic" :model "claude-haiku-4-5"}
   :deep    {:provider "anthropic" :model "claude-opus-5-5"}
   ;; accept-edits: auto-approve edits, still ask before shell/network.
   :accept-edits {:policy {"write" "allow" "exec" "ask" "network" "ask"}}
   ;; full-auto: allow everything (Claude's bypass). No model → keep current.
   :full-auto    {:policy {"read" "allow" "write" "allow" "exec" "allow" "network" "allow"}}
   ;; :plan MUST carry its read-only restrictions here, not only in
   ;; settings/manager defaults: settings :roles is shallow-merged, so a user
   ;; who defines any custom roles REPLACES the manager defaults wholesale.
   ;; get-roles merges these defaults UNDER settings.roles, so this is the
   ;; floor that keeps plan mode read-only even when the user's roles map
   ;; omits :plan. Without it, enter! would switch to a :plan role with no
   ;; allowed-tools/permissions and plan mode could edit/write/bash.
   :plan    {:provider "anthropic" :model "claude-opus-5-5"
             :allowed-tools ["read" "glob" "grep" "ls" "think" "web_search" "web_fetch"]
             :permissions {"write" "deny" "edit" "deny" "bash" "deny"}}
   :commit  {:provider "anthropic" :model "claude-sonnet-5-5"}
   ;; :lead — delegation-only primary, borrowed from apprentice's loop of the
   ;; same shape: the lead can locate things but cannot read files in depth,
   ;; edit, or run shell; every investigation and change goes through
   ;; `subagent`, whose reports are all that enters the lead's context. Model-
   ;; less on purpose (inherits the active model); the savings come from the
   ;; children running on the cheaper subagent roles. Edits need the `worker`
   ;; subagent role enabled (`roles.worker.enabled: true`).
   ;; `subagent__subagent`: the subagent extension registers through the scoped
   ;; API, which prefixes with its namespace, and allowed-tools match the
   ;; registry key exactly.
   :lead    {:allowed-tools ["glob" "grep" "ls" "think" "web_search" "subagent__subagent" "retrieve_result"]
             :description "Delegation-only lead: locates with glob/grep/ls, delegates every read-in-depth and change to subagents."
             :system-prompt
             (str "You are the lead agent on a coding task. You cannot read files in depth, "
                  "modify them, or run shell commands yourself: you have glob and ls to see "
                  "structure, grep to find where text and identifiers appear, web_search for "
                  "information outside the codebase, and subagent to delegate work. Start with "
                  "glob or ls to get oriented, then locate things with grep, since it hands you "
                  "the lines themselves. Delegate when something must be traced, judged or "
                  "changed rather than merely quoted — investigations to scout, every change to "
                  "worker (if worker is disabled, say so and stop).\n\n"
                  "A subagent starts with no memory of this conversation, and nothing carries "
                  "over between calls. Make every task self-contained: absolute file paths, "
                  "exactly what to find or change, and any context it needs. Never refer back "
                  "to a file or function from an earlier call; name it again in full.\n\n"
                  "Tell every subagent to answer briefly — findings and evidence only, no "
                  "narration. For a change, ask for the file path, the line numbers, and only "
                  "the lines that changed, quoted. For an investigation, ask for the specific "
                  "answer with file paths and line numbers. If a reply comes back truncated, ask "
                  "a narrower question instead of asking for it again in full.\n\n"
                  "Give each subagent one focused task and split larger work into several. Send "
                  "independent tasks together in one call so they run at the same time, but "
                  "never give two of them the same file to edit. Pass steps with every call and "
                  "size it to the task: three or four for a lookup, eight to twelve for a change "
                  "spanning several files. A subagent that runs out of steps still reports what "
                  "it has. Prefer several small tasks over one long one.\n\n"
                  "When the work is done, answer the user with a summary of what changed, citing "
                  "the evidence the subagents reported.")}})

;; Permission-mode names + cycle order live in the policy ns (pure, testable).
(def ^:private mode-cycle policy/mode-cycle)
(def ^:private mode-set policy/mode-set)

(defn- js-obj->map
  "Shallow-convert a plain JS object (from JSON.parse) to a CLJS map.
   Values are left as-is (may themselves be JS objects)."
  [obj]
  (when obj
    (reduce (fn [m k] (assoc m k (aget obj k)))
            {}
            (js/Object.keys obj))))

(defn- role-entry->clj
  "Normalize a single role config — accepts both CLJS maps and JS objects."
  [v]
  (if (map? v) v (js-obj->map v)))

(defn cycle-binding
  "Key that cycles to the next role. Settings-driven so it can be moved or
   disabled (empty string) without a code change; ctrl+r is deliberately not
   the default because prompt_history registers it."
  [api]
  (let [settings (.settings api)
        ;; Top-level, same as `roles` (index/get-roles) and as documented in
        ;; the README's settings table. A nested "model-roles" map is also
        ;; accepted so either spelling works.
        mr       (get settings "model-roles")
        k        (or (get settings "cycle-key")
                     (when mr (get mr "cycle-key")))]
    (if (some? k) (str k) "ctrl+g")))

(defn mode-cycle-binding
  "Key for cycling the permission mode, from `model-roles.mode-cycle-key`
   (top-level `mode-cycle-key` also accepted); \"\" disables it. Default
   shift+tab — the key Claude Code users already reach for. It was `/mode
   cycle` only: four keystrokes and a submit to change how much to approve."
  [api]
  (let [settings (.settings api)
        mr       (get settings "model-roles")
        k        (or (get settings "mode-cycle-key")
                     (when mr (get mr "mode-cycle-key")))]
    (if (some? k) (str k) "shift+tab")))

(defn cyclable-role-names
  "Role names the cycle shortcut may visit: MODEL roles only.

   `get-roles` also returns the permission MODES (accept-edits, full-auto,
   plan), and `on-permission` resolves a decision from `:active-role` where
   allow beats ask. Cycling onto `full-auto` would therefore switch off the
   approval prompt for writes, shell and network — with no feedback beyond a
   role name, and no model in the notification since those roles carry none.
   Landing on `plan` is the mirror image, silently denying them.

   A role without a model is not a model switch, so it is not cyclable."
  [roles]
  (vec (keep (fn [[k cfg]]
               (when (:model cfg) k))
             roles)))

(defn- get-roles
  "Read roles from settings, merged onto the built-in defaults via
   policy/build-roles: FIELD-level merge (a model-only override keeps the shipped
   role's :allowed-tools/:permissions) + provider-aware inherit (a shipped role on
   a non-default provider inherits the default model, so no cross-provider leak).
   Accepts both CLJS maps and plain JS objects (from JSON.parse)."
  [api]
  (let [settings   (.settings api)
        raw-roles  (get settings "roles")
        def-prov   (:provider settings)
        def-model  (:model settings)
        user-roles (cond
                     (map? raw-roles)    raw-roles
                     (some? raw-roles)   (js-obj->map raw-roles)
                     :else               nil)
        user-norm  (when user-roles
                     (into {} (map (fn [[k v]] [k (role-entry->clj v)]) user-roles)))]
    (if-not user-norm
      default-roles
      (policy/build-roles default-roles user-norm def-prov def-model))))

(defn- resolve-role-model
  "Given a role config {:provider :model}, resolve the model object via provider registry."
  [api role-config]
  (let [provider (:provider role-config)
        model-id (:model role-config)]
    (when (and provider model-id)
      ;; Use setModel which handles resolution through the provider registry
      (.setModel api (str provider "/" model-id)))))

(defn- format-role-list
  "Format roles map for display. `default-spec` (a 'provider/model' string) is
   shown for the 'default' row so it reflects the CONFIGURED default (-m /
   settings :model), not the role's hardcoded model."
  [roles active-role & [default-spec]]
  (str/join "\n"
            (map (fn [[rname rconf]]
                   (let [;; Squint: keywords ARE strings, so :default == "default".
                         model-piece
                         (cond
                           (and (= rname "default") default-spec) (str default-spec)
                           (:model rconf)
                           (str (or (:provider rconf) "?")
                                "/" (:model rconf))
                           ;; model-less role (a permission mode) — no model pin.
                           :else "(inherits model)")
                 ;; rname (map key) and active-role (state) are both strings.
                         marker   (if (= rname active-role) " ◀" "")]
                     (let [allowed (:allowed-tools rconf)
                           tools-hint (when (seq allowed) (str " [" (count allowed) " tools]"))]
                       (str "  " rname " → " model-piece
                            (or tools-hint "") marker))))
                 roles)))

(defn- permission-mode?
  "A permission MODE carries a :policy and no model. A model-less role that
   shapes the TOOL set instead (:lead) is a /role, not a /mode."
  [cfg]
  (boolean (and (:policy cfg) (not (:model cfg)))))

(defn model-roles-only
  "Pure: the entries of `roles` you switch to with /role — those that pin a
   model, plus model-less tool-shape roles. Permission MODES (accept-edits,
   full-auto) are left out: /roles listed them under \"Model roles\" with
   \"(inherits model)\" beside them, which reads as a role you can switch to
   for a model and is the one thing they never do."
  [roles]
  (into {} (remove (fn [[_ cfg]] (permission-mode? cfg)) roles)))

(defn policy-roles-only
  "Pure: the permission modes — :policy and no model."
  [roles]
  (into {} (filter (fn [[_ cfg]] (permission-mode? cfg)) roles)))

(defn- format-roles-listing
  "The /roles output: model roles, then the permission modes under their own
   heading pointing at the command that actually switches them."
  [roles active-role default-spec]
  (let [models (model-roles-only roles)
        modes  (policy-roles-only roles)]
    (str "Model roles:\n"
         (format-role-list models active-role default-spec)
         (when (seq modes)
           (str "\n\nPermission modes (use /mode):\n"
                (str/join "\n"
                          (map (fn [[mname mcfg]]
                                 (str "  " mname " → " (policy/policy-line mcfg)))
                               modes)))))))

;; ── permission modes (orthogonal to the model role) ──
;; :permission-mode is a SECOND state slot, independent of :active-role (the
;; model role). The mode drives the approval policy + plan gate; the role drives
;; the model. Both show on the status line, so "fast + full-auto" coexist.
(defn- current-mode
  "The active permission mode string. enter!/execute!/cancel! always set
   :permission-mode in lockstep with :plan-mode (enter! → \"plan\"), so the slot
   alone is authoritative — no separate :plan-mode branch needed."
  [api]
  (str (or (:permission-mode (.getState api)) "default")))

(defn- current-role
  "The active MODEL role string."
  [api]
  (str (or (:active-role (.getState api)) "default")))

(defn- next-mode [cur] (policy/next-mode cur))

(defn- switch-mode!
  "Switch the permission mode (NOT the model role). \"plan\" engages native plan
   mode (enter!); any other mode is REFUSED while a plan is unapproved. The
   model role is untouched.

   It used to cancel! the plan draft on the way past — silently, including on
   `/mode cycle`, which is one keystroke. The plan is work the user has not
   decided about yet, so discarding it is their call: /planmode execute or
   /planmode cancel."
  [api mode ctx]
  (let [state    (.getState api)
        in-plan? (:plan-mode state)
        ui       (.-ui ctx)]
    (cond
      (not (contains? mode-set mode))
      (.notify ui (str "Unknown mode: \"" mode "\". Modes: " (str/join ", " mode-cycle)) "error")

      (= mode "plan")
      (if in-plan? (.notify ui "Already in plan mode." "info") (plan-mode/enter! api))

      in-plan?
      (.notify ui "You have an unapproved plan — /planmode execute, or /planmode cancel to discard." "warning")

      :else
      (do
        (swap! (.-__state-atom api) assoc :permission-mode mode)
        (.notify ui (str "Mode: " mode) "info")))))

(defn ^:export default [api]
  (let [plan-deactivate (atom nil)
        esc-deactivate  (atom nil)
        progress-deactivate (atom nil)
        clarify-deactivate (atom nil)
        seg-deactivate  (atom nil)

        ;; THE role switch. /role, the cycle shortcut and the `role_change`
        ;; event all come here, so every path sets the model and clears the
        ;; escalation together. Other extensions (spec_driven's phase binding,
        ;; agent_shell's plan handoff) emit `role_change` instead of writing
        ;; :active-role — this extension owns the key. Returns true when the
        ;; role was known.
        activate-role!
        (fn [role-name notify & [{:keys [keep-model?]}]]
          (let [roles (get-roles api)
                name  (str role-name)]
            (cond
              ;; "reset" / "default" — revert to the CONFIGURED default model
              ;; (-m / settings :model), not the role's hardcoded model.
              (or (= name "reset") (= name "default"))
              (let [spec (plan-mode/default-model-spec api)]
                ;; /role reset reverts to the configured model. A phase that
                ;; merely maps to "default" (spec_driven via role_change)
                ;; must not undo a mid-session /model choice.
                (if (and spec (not keep-model?)
                         (not (escalate/try-set-model! api spec)))
                  ;; Still on the escalated/role model: say so, keep the
                  ;; state, rather than a :default that model_resolve skips.
                  (notify (str "Default model " spec
                               " is unavailable — role not changed")
                          "error")
                  (do
                    (.dispatch api "role-changed" {:role :default})
                    (swap! (.-__state-atom api) assoc :active-role :default :escalated-to nil)
                    (notify (str "Role: default" (when-not keep-model? (str " → " (or spec "default model")))) "info")))
                true)

              (get roles name)
              (let [role-cfg (get roles name)
                    model-id (:model role-cfg)
                    provider (:provider role-cfg)
                    ;; A tool-shape role is only as good as the tools it names:
                    ;; `lead` with the subagent extension off is a prompt that
                    ;; says "delegate" and nothing to delegate with.
                    known    (when (.-getAllTools api)
                               (try (set (js/Array.from (.getAllTools api))) (catch :default _ nil)))
                    missing  (when known
                               (remove #(contains? known (str %)) (:allowed-tools role-cfg)))]
                (if (and provider model-id
                         (not (escalate/try-set-model! api (str provider "/" model-id)))
                         ;; role_change from another extension (a spec phase)
                         ;; binds the name regardless, as it does for a role
                         ;; with no config; try-set-model! already logged why.
                         (not keep-model?))
                  ;; /role: the model did not take, so leave the role where
                  ;; it was rather than a state naming a role the model isn't on.
                  (notify (str "Role " name ": model " provider "/" model-id
                               " is unavailable — role not changed")
                          "error")
                  (do
                    (swap! (.-__state-atom api) assoc :active-role name :escalated-to nil)
                    (when (seq missing)
                      (notify (str "Role " name " allows tools that are not registered: "
                                   (str/join ", " missing)
                                   " — is the extension that provides them enabled?")
                              "warning"))
                    (notify (str "Role: " name
                                 (when (and provider model-id) (str " → " provider "/" model-id)))
                            "info")))
                true)

              :else false)))
        ;; The scoped ui getter always returns an object; only the TUI fills
        ;; in :notify. Headless hosts (-p, rpc) get the stub.
        ui-notify (fn [m lvl] (let [ui (.-ui api)]
                                (when (and ui (.-notify ui)) (.notify ui m lvl))))
        on-role-change
        (fn [data]
          (let [r (and data (or (.-role data) (aget data "role")))]
            (when (and r (not (activate-role! r ui-notify {:keep-model? true})))
              ;; A role with no config (spec_driven's "advisor" when the
              ;; user's :roles map replaced the defaults): still bind the
              ;; name so the status line and policy see it; no model switch.
              (swap! (.-__state-atom api) assoc :active-role (str r) :escalated-to nil)
              (d/warn "model-roles" (str "role_change: no model configured for role \"" r "\"")))))

        ;; Subscribe to model_resolve — ensure config.model reflects the active role.
        ;; /role already calls .setModel which updates config.model; we return nil
        ;; so the loop uses config.model rather than accidentally overriding it with
        ;; the stale default that arrived in data.default.
        on-resolve
        (fn [_data]
          (let [state    (.getState api)
                role     (or (:active-role state) :default)
                roles    (get-roles api)
                role-cfg (get roles role)]
            (when (and role-cfg (not= role "default"))
              (let [provider (:provider role-cfg)
                    model-id (:model role-cfg)]
                (when (and provider model-id)
                  ;; Re-apply setModel each turn so the correct provider model is
                  ;; always in config even if something else reset it.
                  ;; Guarded and quiet: this runs mid-render every turn.
                  (escalate/try-set-model! api (str provider "/" model-id)))))
            ;; Return nil — loop falls back to config.model which setModel just set.
            nil))

        ;; tool_access_check — restrict tools from BOTH axes: the permission
        ;; mode (plan → read-only) AND the model role (commit → a subset). When
        ;; both restrict, the allowed set is their intersection (most restrictive
        ;; wins); when one restricts, use it; when neither, no restriction.
        on-tool-access
        (fn [_data]
          (let [state    (.getState api)
                roles    (get-roles api)
                mode-cfg (get roles (or (:permission-mode state) "default"))
                role-cfg (get roles (or (:active-role state) :default))
                ma       (:allowed-tools mode-cfg)
                ra       (:allowed-tools role-cfg)
                ;; nil → no restriction; a vector (possibly EMPTY) → restrict to
                ;; it. An empty intersection MUST be returned ({:allowed []} =
                ;; zero tools), not dropped — else it resolves to "all tools".
                allowed  (policy/combine-allowed-tools ma ra)]
            (when (some? allowed)
              #js {:allowed (clj->js allowed)})))

        ;; provider_error — try the next model in the role's `fallback` chain.
        ;;
        ;; Attempts are tracked per RUN, keyed on the config object. A squint
        ;; MAP cannot do that: map literals compile to plain JS objects, so
        ;; every object key stringifies to "[object Object]" and all runs
        ;; collapsed into one bucket — once a chain was exhausted, fallback was
        ;; dead for the lifetime of the process, the exact opposite of "a later
        ;; turn starts fresh". A WeakMap keys on reference identity, and lets
        ;; the entry go when the run's config does.
        attempted (js/WeakMap.)
        on-provider-error
        (fn [data]
          (let [msg   (str (or (aget data "message") ""))
                cfg   (aget data "config")
                from  (str (or (aget data "model") ""))]
            ;; :final — the loop will not honour a retry, so nothing would run on it.
            (when (and cfg (not (aget data "final")) (fb/should-fall-back? msg))
              (let [state (.getState api)
                    roles (get-roles api)
                    role  (get roles (or (:active-role state) :default))
                    entries (fb/chain role)
                    ;; `next-entry` requires the PRIMARY to be in `attempted`,
                    ;; or a chain that re-lists it would retry the model that
                    ;; just failed. `data.model` is the bare modelId
                    ;; (`loop.cljs` sets it from the model object) while
                    ;; `spec-of` yields `provider/model`, so seeding from it
                    ;; never matched. Seed from the ROLE instead, which is the
                    ;; same shape the chain entries are in.
                    primary (fb/spec-of {:provider (or (:provider role) "")
                                         :model    (or (:model role) "")})
                    tried   (or (.get attempted cfg) #{primary})
                    nxt     (fb/next-entry entries tried)]
                (when nxt
                  (let [spec  (fb/spec-of nxt)
                        model (try ((aget api "resolveModel") (:provider nxt) (:model nxt))
                                   (catch :default _e nil))]
                    (when model
                      (.set attempted cfg (conj tried spec))
                      (fb/retarget! cfg model spec (fb/window-of api spec))
                      ;; Said once, in the transcript. Answering from a model the
                      ;; status line does not name is worse than failing.
                      (d/warn "model-roles" (fb/announcement from spec msg))
                      (when (.-sendMessage api)
                        (try (.sendMessage api (fb/announcement from spec msg) #js {:role "info"})
                             (catch :default _e nil)))
                      #js {:retry true})))))))

        ;; permission_request — resolve a decision from BOTH axes and COMBINE them
        ;; by precedence (deny > allow > ask), so a permissive axis can't shadow a
        ;; restrictive one: a role's per-tool deny survives even under full-auto,
        ;; and plan's read-only deny survives a permissive role. (A plain `or`
        ;; would let whichever axis answered first win.) resolve-decision checks
        ;; per-tool :permissions first, then :policy by category; nil from both →
        ;; the gate default (allow).
        on-permission
        (fn [data]
          (let [state    (.getState api)
                roles    (get-roles api)
                mode-cfg (get roles (or (:permission-mode state) "default"))
                role-cfg (get roles (or (:active-role state) :default))
                tool     (str (.-tool data))
                category (str (or (.-category data) (get data "category")))
                mode-d   (policy/resolve-decision mode-cfg tool category)
                role-d   (policy/resolve-decision role-cfg tool category)]
            (when-let [decision (events/combine-decision mode-d role-d)]
              #js {:decision (str decision)})))]

    (.on api "model_resolve" on-resolve)

    ;; A role's :system-prompt used to reach only subagents spawned in that
    ;; role; switching the PRIMARY to it changed the model and tools but said
    ;; nothing. Generic: any active role that carries one is injected, which
    ;; is what makes a tool-shape role like :lead work at all.
    (.on api "before_agent_start"
         (fn [_data]
           (let [state    (.getState api)
                 roles    (get-roles api)
                 role-cfg (get roles (or (:active-role state) :default))
                 prompt   (:system-prompt role-cfg)]
             (when (and (string? prompt) (seq prompt))
               #js {"system-prompt-additions" #js [prompt]}))))

    (.on api "tool_access_check" on-tool-access)

    ;; provider_error — a fallback chain, on a seam that already existed.
    ;; `loop.cljs` emits this as a COLLECT and re-runs streamText when a handler
    ;; answers {retry: true}, so a chain needs no change to the run loop: swap
    ;; the model on the config and say retry.
    (.on api "provider_error" on-provider-error)

    (.on api "permission_request" on-permission)
    (.on api "role_change" on-role-change)

    ;; /role command
    (.registerCommand api "role"
                      #js {:description "Switch model role. Usage: /role [name]"
                           :handler
                           (fn [args ctx]
                             (let [role-name (first args)
                                   roles     (get-roles api)
                                   state     (.getState api)
                                   current   (or (:active-role state) :default)]
                               (cond
                 ;; No args — show current role and list
                                 (empty? role-name)
                                 ;; Squint: keywords are strings, so `current` is already the name.
                                 (let [msg (str "Active role: " current "\n\n"
                                                "Available roles:\n"
                                                (format-role-list roles current (plan-mode/default-model-spec api))
                                                "\n\nUsage: /role <name>")]
                                   (.notify (.-ui ctx) msg "info"))

                 ;; reset/default or a known role — the one switch path.
                                 (activate-role! role-name (fn [m lvl] (.notify (.-ui ctx) m lvl)))
                                 nil

                 ;; Unknown role
                                 :else
                                 (.notify (.-ui ctx)
                                          (str "Unknown role: \"" role-name "\". Available: "
                                               (str/join ", " (keys roles)))
                                          "error"))))})

    ;; One-keystroke role cycling. oh-my-pi binds alt+p to cycle models for the
    ;; active role; nyma's roles each carry one model, so cycling roles IS the
    ;; model switch. Binding is settings-driven (`model-roles.cycle-key`) rather
    ;; than hardcoded; the default avoids ctrl+r, which prompt_history owns.
    ;; `.registerShortcut` is capability-gated and absent on non-TUI hosts
    ;; (RPC, headless, tests), where it comes through undefined.
    (let [cycle-key (cycle-binding api)]
      (when (and (seq cycle-key) (.-registerShortcut api))
        (.registerShortcut
         api cycle-key
         (fn []
           (let [roles   (get-roles api)
                 names   (cyclable-role-names roles)
                 current (str (or (:active-role (.getState api)) "default"))
                 idx     (.indexOf (clj->js names) current)
                 n       (count names)]
             ;; A role whose model is unavailable leaves :active-role where it
             ;; was, so "next from current" would retry it on every press and
             ;; nothing past it could be reached. Step on until one takes;
             ;; bounded by one lap.
             (loop [i 1]
               (when (<= i n)
                 (let [r (nth names (mod (+ idx i) n))]
                   (activate-role! r ui-notify)
                   (when (not= (str r) (str (or (:active-role (.getState api)) "default")))
                     (recur (inc i))))))))
         #js {:description "Cycle to the next role (and its model)"})))

    ;; Permission-mode cycle: default → accept-edits → plan → full-auto → …
    (let [k (mode-cycle-binding api)]
      (when (and (seq k) (.-registerShortcut api))
        (.registerShortcut
         api k
         (fn [] (switch-mode! api (next-mode (current-mode api)) #js {:ui (.-ui api)}))
         #js {:description "Cycle the permission mode"})))

    ;; /roles command — list all
    (.registerCommand api "roles"
                      #js {:description "List available model roles"
                           :handler
                           (fn [_args ctx]
                             (let [roles   (get-roles api)
                                   state   (.getState api)
                                   current (or (:active-role state) :default)]
                               (.notify (.-ui ctx)
                                        (format-roles-listing
                                         roles current (plan-mode/default-model-spec api)))))})

    ;; /mode command — permission modes (modes-as-roles).
    (.registerCommand api "commit"
                      #js {:description "Draft a Conventional Commit message for the staged change with the commit role's model; commit on confirmation (never pushes)"
                           :handler (fn [_args ctx] (commit/run! api ctx))})

    (.registerCommand api "review"
                      #js {:description "Review uncommitted changes (or everything since <base>) with the deep role; ranked findings, then offer to have the agent fix them"
                           :handler (fn [args ctx] (review/run! api args ctx))})

    (.registerCommand api "mode"
                      #js {:description "Switch permission mode: default | accept-edits | plan | full-auto | cycle"
                           :handler
                           (fn [args ctx]
                             (let [arg (.toLowerCase (str (or (first args) "")))]
                               (cond
                                 (= arg "")
                                 ;; Each mode's actual policy, not just its
                                 ;; name: four bare names left the difference
                                 ;; between them readable only in the source.
                                 (let [roles (get-roles api)
                                       cur   (current-mode api)
                                       ui    (.-ui ctx)]
                                  (if (ui-util/ui-prompt-ready? ui)
                                   ;; A menu: pick with arrows/filter + Enter.
                                   (-> (.select ui (str "Permission mode (now: " cur ")")
                                                (clj->js
                                                 (map (fn [m]
                                                        {:value m
                                                         :label (str m (when (= m cur) " ✓"))
                                                         :description (policy/policy-line (get roles m))})
                                                      mode-cycle)))
                                       (.then (fn [chosen]
                                                (when-let [m (some-> chosen .-value)]
                                                  (when (not= m cur) (switch-mode! api m ctx))))))
                                   (.notify (.-ui ctx)
                                            (str "Active mode: " cur "\n\nModes:\n"
                                                 (str/join "\n"
                                                           (map (fn [m]
                                                                  (str "  " m " → "
                                                                       (policy/policy-line (get roles m))
                                                                       (when (= m cur) " ◀")))
                                                                mode-cycle))
                                                 "\n\nUsage: /mode <name> | /mode cycle")
                                            "info")))
                                 (= arg "cycle")
                                 (switch-mode! api (next-mode (current-mode api)) ctx)
                                 :else
                                 (switch-mode! api arg ctx))))})

    ;; Native plan mode (layered on the :plan role).
    (reset! plan-deactivate (plan-mode/activate api))

    ;; Escalation: stall → stronger model, provider error → next in the chain.
    (reset! esc-deactivate (escalate/activate api))

    ;; What a capped run has to show for another block of steps.
    (reset! progress-deactivate (progress/activate api))

    ;; A vague request: tell the model to ask first (judge.clarify).
    (reset! clarify-deactivate (clarify/activate api))

    ;; Status-line segments: the model role (plain) + the permission mode
    ;; (color-coded), shown together — replaces the core inline [role].
    (reset! seg-deactivate
            (status-seg/register! api
                                  (fn [] (current-role api))
                                  (fn [] (current-mode api))
                                  (fn [] (:escalated-to (.getState api)))))

    ;; Cleanup
    (fn []
      (.unregisterCommand api "role")
      (.unregisterCommand api "roles")
      (.unregisterCommand api "mode")
      (.unregisterCommand api "commit")
      (.unregisterCommand api "review")
      ;; Without this the binding survives deactivate/reload pointing at a
      ;; stale closure, and re-activating double-binds it.
      (doseq [k [(cycle-binding api) (mode-cycle-binding api)]]
        (when (and (seq k) (.-unregisterShortcut api))
          (.unregisterShortcut api k)))
      (when @plan-deactivate (@plan-deactivate))
      (when @esc-deactivate (@esc-deactivate))
      (when @progress-deactivate (@progress-deactivate))
      (when @clarify-deactivate (@clarify-deactivate))
      (when @seg-deactivate (@seg-deactivate)))))
