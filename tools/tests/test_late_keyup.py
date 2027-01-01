#!/usr/bin/env python3
"""TX-L1: every key-up the UI queues is dropped when its unkey already waits behind it.

The firmware crate has no host tests, so this reads its sources; the rule itself is tested in
`crates/ferrite-core/src/cmdq.rs` and `crates/ferrite-app/src/tests/late_key.rs`.
"""
import os
import re
import unittest

TASKS = os.path.join(os.path.dirname(os.path.abspath(__file__)), "../../firmware/src/tasks")
REPO = os.path.abspath(os.path.join(TASKS, "..", "..", ".."))


def body(path, name):
    with open(os.path.join(TASKS, path)) as f:
        src = f.read()
    at = re.search(r"^( *)(?:pub(?:\(\w+\))? )?(?:async )?fn %s\b" % name, src, re.M)
    end = src.index("\n%s}\n" % at[1], at.end())
    return re.sub(r"//[^\n]*", "", src[at.end():end])


class LateKeyUp(unittest.TestCase):
    def test_release_accounts_for_kept_supplies_and_wake(self):
        release = body("radio/ssb.rs", "release")
        self.assertLess(release.index("release_rx("), release.index("ldo_release()"))
        self.assertNotIn("self.ldo_kept = 0", release)
        self.assertIn("self.save.asleep()", release)
        self.assertIn("adc::read(adc::CH_PA1)", body("radio/tx.rs", "battery_ok"))
        self.assertIn("self.battery_ok()", body("radio/ssb.rs", "ssb_edge"))
        self.assertIn("self.battery_ok()", body("radio/ssb.rs", "beat"))


    def test_owner_before_receive_and_detection_independent_stop(self):
        tick = body("radio/tick.rs", "tick")
        for op in ("mcu_temp(", "seek_poll(", "fm_poll(", "sq_cal(", "vox_poll(", "if hf {", "self.save.tick("):
            self.assertLess(tick.index("life::service("), tick.index(op))
        cal = body("radio/tick.rs", "sq_cal")
        self.assertLess(cal.index("tx_owns()"), cal.index("SQ_CAL.try_take"))
        self.assertIn("radio::boot_tx_off()", body("../board.rs", "init"))
        boot = body("radio/mod.rs", "boot_tx_off")
        self.assertIn("for cs in BK_CS", boot)
        self.assertIn("reg::POWER, 0", boot)
        main = body("../main.rs", "main")
        self.assertLess(main.index("board::init()"), main.index("restart::at_start"))
        self.assertIn("NVIC_ICPR", body("../hal/edge.rs", "stop"))

    def test_the_count_goes_out_before_any_command(self):
        src = body("ui.rs", "to_radio")
        self.assertIn("app.unkeys_asked()", src)
        self.assertLess(src.index("app.unkeys_asked()"), src.index("RADIO.try_send("))

    def test_every_command_is_counted_before_it_runs(self):
        src = body("radio/cmd.rs", "admit")
        self.assertLess(src.index("self.tx.unkeys.take(&c);"), src.index("life::command("))
        task = body("radio/mod.rs", "task")
        self.assertLess(task.index("r.admit(c).await"), task.index("r.route_begin()"))
        self.assertLess(task.index("r.admit(c).await"), task.index("r.cmd(c).await"))
        lease = body("radio/cmd.rs", "lease_check")
        self.assertLess(lease.index("self.admit(c).await"), lease.index("self.cmd(c).await"))

    def test_both_key_ups_look_before_they_key(self):
        # transmit() takes its plan in the shared gate; sat_key() takes it inline.
        src = body("radio/tx.rs", "transmit")
        self.assertRegex(src, r"if self\.key_up_over\(\w+\) \{\s*return;", "transmit")
        self.assertLess(src.index("key_up_over("), src.index("self.tx_gate("), "transmit")
        gate = body("radio/tx.rs", "tx_gate")
        self.assertLess(gate.index("self.tx.plan.take()"), gate.index("txgate::check"), "tx_gate")
        src = body("radio/sat.rs", "sat_key")
        self.assertRegex(src, r"if self\.key_up_over\(\w+\) \{\s*return;", "sat_key")
        self.assertLess(src.index("key_up_over("), src.index("self.tx_gate("), "sat_key")
        # after the crossband's own unkey, which can wait too
        src = body("radio/cmd.rs", "cmd")
        self.assertLess(src.index("self.xb_hold(true)"), src.index("self.transmit(slot, on, None)"))

    def test_a_dropped_key_up_leaves_no_plan(self):
        self.assertIn("self.tx.plan = None;", body("radio/tx.rs", "key_up_over"))

    def test_unkey_accept_publishes_before_any_take_can_preempt(self):
        # The Radio interrupt can preempt between the ring push and any later publish, so the publish
        # is coupled to the accept inside the single push funnel: Outbox::push hands the post-push
        # count (drops and u8 wrap already settled) to the firmware hook under a short firmware-only
        # mask. No spinning, no waiting; the handover still publishes first itself.
        with open(os.path.join(REPO, "crates/ferrite-app/src/lib.rs")) as f:
            lib = f.read()
        self.assertIn("fn set_unkeys_publisher", lib)
        push = lib.index("fn push(&mut self, c: RadioCmd)")
        window = lib[push:push + 600]
        self.assertIn("self.q.push(c)", window)
        self.assertIn("publish", window)
        self.assertIn("self.q.unkeys()", window)
        self.assertLess(window.index("self.q.push(c)"), window.index("self.q.unkeys()"))
        self.assertIn("masked(", window)
        self.assertIn("critical_section", lib)
        with open(os.path.join(REPO, "crates/ferrite-app/Cargo.toml")) as f:
            manifest = f.read()
        self.assertIn('target_os = "none"', manifest)
        with open(os.path.join(REPO, "firmware/src/tasks/ui.rs")) as f:
            ui = f.read()
        # Firmware registers no hook: the push stores the app static itself, so no dynamic call
        # remains. The handover still publishes first, to the same static the Radio task reads.
        self.assertNotIn("set_unkeys_publisher", ui)
        self.assertIn("ferrite_app::UNKEYS_PUBLISHED.store(app.unkeys_asked()", ui)

    def test_firmware_publish_is_a_static_store(self):
        # The stack analyzer rejects any dynamic call in Outbox::push (the old hook compiled to a
        # blx through a fn pointer): on firmware the push stores the post-push count to a static,
        # no fn pointer involved. Host builds keep the hook, where nothing preempts.
        with open(os.path.join(REPO, "crates/ferrite-app/src/lib.rs")) as f:
            lib = f.read()
        self.assertIn("UNKEYS_PUBLISHED", lib)
        push = lib.index("fn push(&mut self, c: RadioCmd)")
        window = lib[push:push + 900]
        self.assertIn("UNKEYS_PUBLISHED.store(self.q.unkeys()", window)
        self.assertIn('cfg(target_os = "none")', window)
        # The Radio task reads the same app static, and the old firmware counter is gone: one
        # counter, written by the push and the handover, read by the Radio task.
        with open(os.path.join(REPO, "firmware/src/tasks/radio/tx.rs")) as f:
            tx = f.read()
        self.assertIn("ferrite_app::UNKEYS_PUBLISHED.load(", tx)
        with open(os.path.join(REPO, "firmware/src/chan.rs")) as f:
            chan = f.read()
        self.assertNotIn("UNKEYS_ASKED", chan)

    def test_the_lock_lists_what_the_app_builds_on(self):
        # crates/ferrite-app/Cargo.toml names critical-section: the root lock's ferrite-app stanza
        # must too, or a firmware build resolves it differently from the manifest.
        with open(os.path.join(REPO, "Cargo.lock")) as f:
            lock = f.read()
        stanza = lock[lock.index('name = "ferrite-app"'):]
        stanza = stanza[:stanza.index("[[package]]")]
        self.assertIn('"critical-section"', stanza)


if __name__ == "__main__":
    unittest.main()
