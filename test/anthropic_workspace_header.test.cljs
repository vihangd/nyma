(ns anthropic-workspace-header.test
  "Anthropic refuses an API key that is not scoped to a workspace unless the
   request carries `anthropic-workspace-id`. nyma had no way to send it: the
   built-in provider was created with the key alone, and `/login` stored only
   a key. The id now comes from ANTHROPIC_WORKSPACE_ID, the
   `anthropic-workspace-id` setting, or the credential of that name — and goes
   ONLY where the request is known to reach api.anthropic.com. A relay with
   `api: anthropic`, the built-in openai and any registry entry send only the
   `headers` written on them."
  (:require ["bun:test" :refer [describe it expect beforeEach afterEach]]
            ["node:fs" :as fs]
            ["node:os" :as os]
            ["node:path" :as path]
            [agent.utils.credentials :as credentials]
            [agent.providers.builtins :as builtins]
            [agent.providers.registry :as registry]
            [agent.extensions.custom-provider-relay.index :as relay]
            [agent.extensions.custom-provider-claude-native.provider :as cn]
            [agent.commands.builtins :refer [handle-login]]
            [agent.modes.interactive :refer [classify-error-message]]))

(def ^:private real-home  (aget js/process.env "HOME"))
(def ^:private real-fetch js/globalThis.fetch)
(def ^:private saved-env  (atom {}))

(defn- set-env! [k v]
  (swap! saved-env assoc k (aget js/process.env k))
  (if (nil? v) (do (js-delete js/process.env k) nil) (aset js/process.env k v)))

(defn- temp-home! [creds]
  (let [dir  (fs/mkdtempSync (path/join (os/tmpdir) "nyma-ws-"))
        nyma (path/join dir ".nyma")]
    (fs/mkdirSync nyma #js {:recursive true})
    (when creds
      (fs/writeFileSync (path/join nyma "credentials.json") (js/JSON.stringify (clj->js creds))))
    (aset js/process.env "HOME" dir)
    dir))

(beforeEach (fn []
              (set-env! "ANTHROPIC_WORKSPACE_ID" nil)
              (set-env! "ANTHROPIC_API_KEY" "sk-test")
              (set-env! "OPENAI_API_KEY" "sk-test")))

(afterEach (fn []
             (doseq [[k v] @saved-env]
               (if (nil? v) (do (js-delete js/process.env k) nil) (aset js/process.env k v)))
             (reset! saved-env {})
             (aset js/process.env "HOME" real-home)
             (aset js/globalThis "fetch" real-fetch)))

(describe "credentials/anthropic-workspace-id"
          (fn []
            (it "env, then settings, then the credential, else nil"
                (fn []
                  (temp-home! {"anthropic-workspace-id" "ws-file"})
                  (-> (expect (credentials/anthropic-workspace-id {})) (.toBe "ws-file"))
                  (-> (expect (credentials/anthropic-workspace-id {:anthropic-workspace-id "ws-cfg"})) (.toBe "ws-cfg"))
                  (set-env! "ANTHROPIC_WORKSPACE_ID" "ws-env")
                  (-> (expect (credentials/anthropic-workspace-id {:anthropic-workspace-id "ws-cfg"})) (.toBe "ws-env"))
                  (set-env! "ANTHROPIC_WORKSPACE_ID" nil)
                  (temp-home! nil)
                  (-> (expect (credentials/anthropic-workspace-id {})) (.toBeNil))
                  (-> (expect (credentials/anthropic-headers {})) (.toBeNil))))))

;; Drive one request through a model and hand back the headers it sent.
(defn- sent-headers [model]
  (let [box (atom nil)]
    (aset js/globalThis "fetch"
          (fn [_url init]
            (reset! box (.-headers init))
            (js/Promise.resolve
             (js/Response. (js/JSON.stringify #js {:type "error" :error #js {:type "x" :message "stop"}})
                           #js {:status 400 :headers #js {"content-type" "application/json"}}))))
    (-> (.doGenerate model #js {:prompt #js [#js {:role "user" :content #js [#js {:type "text" :text "hi"}]}]})
        (.then (fn [_] @box) (fn [_] @box)))))

(defn- header-of [headers name]
  (when headers
    (if (instance? js/Headers headers)
      (.get headers name)
      (or (aget headers name)
          (some (fn [k] (when (= (.toLowerCase k) name) (aget headers k))) (js/Object.keys headers))))))

(describe "the built-in anthropic provider"
          (fn []
            (it "sends the workspace id from settings"
                (fn []
                  (temp-home! nil)
                  (let [model ((:create-model (get (builtins/builtin-providers-for {:anthropic-workspace-id "ws-cfg"}) "anthropic"))
                               "claude-haiku-4-5")]
                    (-> (sent-headers model)
                        (.then (fn [h] (-> (expect (header-of h "anthropic-workspace-id")) (.toBe "ws-cfg"))))))))

            (it "sends nothing when no id is set, and never on openai"
                (fn []
                  (temp-home! nil)
                  (set-env! "ANTHROPIC_WORKSPACE_ID" "ws-env")
                  (let [openai ((:create-model (get builtins/builtin-providers "openai")) "gpt-4o")]
                    (-> (sent-headers openai)
                        (.then (fn [h] (-> (expect (header-of h "anthropic-workspace-id")) (.toBeFalsy))))
                        ;; the id is read when the model is created, so create it after unsetting
                        (.then (fn [] (set-env! "ANTHROPIC_WORKSPACE_ID" nil)
                                 (sent-headers ((:create-model (get builtins/builtin-providers "anthropic")) "claude-haiku-4-5"))))
                        (.then (fn [h] (-> (expect (header-of h "anthropic-workspace-id")) (.toBeFalsy))))))))))

(describe "declared providers send only the headers written on them"
          (fn []
            (it "registry entry with api anthropic: implicit id never, declared headers always"
                (fn []
                  (temp-home! nil)
                  (set-env! "ANTHROPIC_WORKSPACE_ID" "ws-env")
                  (set-env! "G_KEY" "k")
                  (let [bare (registry/build-provider-entry "g" {:api "anthropic" :base-url "https://g.test/v1" :api-key-env "G_KEY"})
                        with (registry/build-provider-entry "g" {:api "anthropic" :base-url "https://g.test/v1" :api-key-env "G_KEY"
                                                                 :headers {"anthropic-workspace-id" "ws-declared" "x-extra" "1"}})]
                    (-> (sent-headers ((:create-model bare) "claude-haiku-4-5"))
                        (.then (fn [h] (-> (expect (header-of h "anthropic-workspace-id")) (.toBeFalsy))))
                        (.then (fn [] (sent-headers ((:create-model with) "claude-haiku-4-5"))))
                        (.then (fn [h]
                                 (-> (expect (header-of h "anthropic-workspace-id")) (.toBe "ws-declared"))
                                 (-> (expect (header-of h "x-extra")) (.toBe "1"))))))))

            (it "relay entries read `headers` in either spelling"
                (fn []
                  (-> (expect (:headers (relay/normalize-entry #js {:name "g" :headers #js {"anthropic-workspace-id" "w"}})))
                      (.toEqual #js {"anthropic-workspace-id" "w"}))
                  (-> (expect (:headers (relay/normalize-entry #js {:name "g"}))) (.toBeNil))))))

(describe "claude-native"
          (fn []
            (it "adds the header only when given an id"
                (fn []
                  (-> (expect (aget (cn/build-headers "k" nil "ws-1") "anthropic-workspace-id")) (.toBe "ws-1"))
                  (-> (expect (aget (cn/build-headers "k" nil nil) "anthropic-workspace-id")) (.toBeUndefined))
                  (-> (expect (aget (cn/build-headers "k" "beta-x" "") "anthropic-workspace-id")) (.toBeUndefined))
                  (-> (expect (aget (cn/build-headers "k" "beta-x") "anthropic-beta")) (.toBe "beta-x"))))))

(def ^:private login-agent
  {:provider-registry (registry/create-provider-registry {"anthropic" {} "groq" {}})})

(defn- login-ctx [answers]
  (let [left (atom answers) seen (atom [])]
    {:ctx  #js {:ui #js {:input  (fn [& _] (let [a (first @left)] (swap! left rest) (js/Promise.resolve a)))
                         :notify (fn [msg _] (swap! seen conj msg))}}
     :seen seen}))

(describe "/login anthropic"
          (fn []
            (it "saves the workspace id beside the key, and clears a stale one on a blank answer"
                (fn []
                  (let [dir (temp-home! {"anthropic-workspace-id" "old-ws" "openai" "sk-o"})
                        fp  (path/join dir ".nyma" "credentials.json")
                        {:keys [ctx seen]} (login-ctx ["sk-new" "ws-new"])]
                    (-> (handle-login ["anthropic"] ctx login-agent)
                        (.then (fn []
                                 (let [c (js/JSON.parse (fs/readFileSync fp "utf8"))]
                                   (-> (expect (aget c "anthropic")) (.toBe "sk-new"))
                                   (-> (expect (aget c "anthropic-workspace-id")) (.toBe "ws-new"))
                                   (-> (expect (aget c "openai")) (.toBe "sk-o"))
                                   (-> (expect (last @seen)) (.toContain "workspace ID")))
                                 (handle-login ["anthropic"] (:ctx (login-ctx ["sk-scoped" "  "])) login-agent)))
                        (.then (fn []
                                 (let [c (js/JSON.parse (fs/readFileSync fp "utf8"))]
                                   (-> (expect (aget c "anthropic")) (.toBe "sk-scoped"))
                                   (-> (expect (aget c "anthropic-workspace-id")) (.toBeUndefined)))))))))

            (it "other providers are asked one question only"
                (fn []
                  (let [dir (temp-home! nil)
                        fp  (path/join dir ".nyma" "credentials.json")
                        {:keys [ctx]} (login-ctx ["sk-g"])]
                    (-> (handle-login ["groq"] ctx login-agent)
                        (.then (fn []
                                 (let [c (js/JSON.parse (fs/readFileSync fp "utf8"))]
                                   (-> (expect (aget c "groq")) (.toBe "sk-g"))
                                   (-> (expect (js/Object.keys c)) (.toEqual #js ["groq"])))))))))))

(describe "the error hint"
          (fn []
            (it "names the workspace id, and drops the SDK's empty prefix"
                (fn []
                  (let [m (classify-error-message
                           "No output generated. Check the stream for errors. — This API key is not scoped to a workspace, so this request must include the anthropic-workspace-id header")]
                    (-> (expect (.startsWith m "This API key")) (.toBe true))
                    (-> (expect m) (.toContain "ANTHROPIC_WORKSPACE_ID"))
                    (-> (expect m) (.not.toContain "/login <provider>")))))))
