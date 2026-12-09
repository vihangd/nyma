(ns stall.test
  (:require ["bun:test" :refer [describe it expect]]
            [agent.utils.stall :as stall]))

(describe "stall:repeat-cycle" (fn []
  (it "finds a single call repeated"
      (fn [] (-> (expect (stall/repeat-cycle ["x" "a" "a" "a"] 3)) (.toBe 1))))
  (it "finds every cycle length up to five"
      (fn []
        (doseq [len [2 3 4 5]]
          (let [round (mapv str (range len))]
            (-> (expect (stall/repeat-cycle (vec (concat round round round)) 3)) (.toBe len))))))
  (it "ignores a cycle longer than five"
      (fn [] (let [round (mapv str (range 6))]
               (-> (expect (stall/repeat-cycle (vec (concat round round round)) 3)) (.toBeUndefined)))))
  (it "needs the repeat at the tail"
      (fn [] (-> (expect (stall/repeat-cycle ["a" "a" "a" "b"] 3)) (.toBeUndefined))))
  (it "too few repeats is not a cycle"
      (fn [] (-> (expect (stall/repeat-cycle ["a" "b" "a" "b"] 3)) (.toBeUndefined))))))

(defn- step [tool input output & [text]]
  #js {:text text
       :toolResults #js [#js {:toolName tool :input input :output output}]})

(describe "stall:digest" (fn []
  (it "shows each call with its result, and the files edited"
      (fn []
        (let [d (-> {} (stall/add-step (step "bash" #js {:command "bun test"} "2 failed" "running tests"))
                    (stall/add-step (step "token-suite__multi_edit" #js {:path "src/a.cljs"} "ok")))
              t (stall/digest-text d)]
          (-> (expect t) (.toContain "Files edited: src/a.cljs"))
          (-> (expect t) (.toContain "said: running tests"))
          (-> (expect t) (.toContain "2 failed")))))
  (it "keeps the latest entries and says how many went"
      (fn []
        (let [d (reduce (fn [acc i] (stall/add-step acc (step "read" #js {:path (str "f" i)} "x")))
                        {} (range 40))]
          (-> (expect (count (:lines d))) (.toBe 30))
          (-> (expect (stall/digest-text d)) (.toContain "(10 earlier entries not shown)"))
          (-> (expect (stall/digest-text d)) (.toContain "f39")))))
  (it "a pass that did nothing has no digest"
      (fn [] (-> (expect (stall/digest-text {})) (.toBe ""))))))


(describe "stall:loop-sig" (fn []
  (let [cmd (fn [i] #js {:command (str "mkdir -p empty" i " && /app/extractor empty" i ".tar out; ls -la out")})
        out (fn [t] (str "EXIT=0\ntotal 8\ndrwxr-xr-x 2 root root 4096 Dec  9 " t " .\n"))]
    (it "a counter in the command and a clock in the output are one call repeated"
        (fn [] (-> (expect (stall/loop-sig "bash" (cmd 94) (out "09:48")))
                   (.toBe (stall/loop-sig "bash" (cmd 95) (out "09:49"))))))
    (it "a changed count in the output is not a repeat"
        (fn [] (-> (expect (stall/loop-sig "bash" (cmd 1) "5 failed"))
                   (.not.toBe (stall/loop-sig "bash" (cmd 1) "3 failed")))))
    (it "edit-tool input keeps its digits"
        (fn [] (-> (expect (stall/loop-sig "write" #js {:path "a" :content "x=1"} "ok"))
                   (.not.toBe (stall/loop-sig "write" #js {:path "a" :content "x=2"} "ok")))))
    (it "a content hash still tells outputs apart"
        (fn [] (-> (expect (stall/mask-volatile "9f86d081884c7d65 a.txt"))
                   (.toBe "9f86d081884c7d65 a.txt"))))
    (it "masks dates, durations, uuids and addresses"
        (fn [] (-> (expect (stall/mask-volatile "2026-12-09T09:48:01Z took 0.53s id 123e4567-e89b-12d3-a456-426614174000 at 0x7ffd tmp.AbC123x"))
                   (.toBe "# took # id # at # #")))))))
