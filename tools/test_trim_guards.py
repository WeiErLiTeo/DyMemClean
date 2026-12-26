"""Source-level safety barriers for the Kotlin trim entry points. No device actions."""
from pathlib import Path
import unittest

base = Path(__file__).resolve().parents[1] / 'app/src/main/java/com/dyclean/searchmid/hook'
mem = (base / 'MemoryGuardEngine.kt').read_text()
slim = (base / 'ExtremeMemSlimmer.kt').read_text()

def body(src, name):
    return src.split('fun '+name+'(',1)[1].split('\n    }',1)[0]

class TrimSafety(unittest.TestCase):
    maxDiff = 100
    def test_home_is_not_background(self):
        home = body(mem, 'schedulePageReturnTrimIfBackHome')
        self.assertFalse('triggerExtremeShrink(' in home, 'home navigation triggers code-page trim')
    def test_sweeper_requires_started_activity(self):
        self.assertNotIn('startForegroundDetachedPoolSweeper(',mem)
        self.assertIn('startedActivityCount.get() > 0',body(mem,'budgetEligible'))
        self.assertIn('budgetEligible()',body(mem,'startNativeAndIdleSentinel'))
        self.assertIn('budgetEligible()',body(mem,'scheduleIdleActiveCacheTrim'))
    def test_cpp_worker_rechecks_state(self):
        prep = body(slim,'triggerCppMemTrimAsync').split('workerExecutor.execute {',1)[1].split('nativeCppAnalyzeAndPageout',1)[0]
        self.assertIn('deepColdPageout != isAppInBackground.get()',prep)
    def test_shrink_rechecks_state(self):
        prep = body(slim,'triggerExtremeShrink').split('val cl',1)[0]
        self.assertIn('!isAppInBackground.get()',prep)
    def test_tail_does_not_follow_user_into_foreground(self):
        tail=body(slim,'triggerExtremeShrink').split('workerExecutor.execute {',1)[1].split('nativePurgeAllocator()',1)[0]
        self.assertIn('!isAppInBackground.get()',tail)
    def test_no_old_timeout_cancels_new_idle_task(self):
        s=body(mem,'scheduleIdleActiveCacheTrim')
        self.assertTrue('compareAndSet(ticket, null)' in s and 'compareAndSet(null, ticket)' in s, 'idle callbacks must be scoped to one ticket')
    def test_explicit_swap_and_dirty_labels(self):
        log=body(slim,'triggerCppMemTrimAsync')
        self.assertTrue('SwapPss=' in log and 'PrivateDirty=' in log, 'name actual smaps fields')
    def test_budget_and_home_return_serialize_sqlite_before_purge(self):
        idle=body(mem,'scheduleIdleActiveCacheTrim')
        self.assertIn('skipNativePurge = true',idle,'budget trim must not double-trigger native purge across two executors')
        home=body(mem,'schedulePageReturnTrimIfBackHome')
        bg_block=home.split('backgroundWorker.execute {',1)[1].split('\n                }',1)[0]
        self.assertIn('SQLiteDatabase.releaseMemory()',bg_block)
        self.assertIn('triggerPurgeAllocatorOnly(',bg_block)
        self.assertLess(bg_block.index('SQLiteDatabase.releaseMemory()'),bg_block.index('triggerPurgeAllocatorOnly('))

if __name__=='__main__':
    unittest.main(verbosity=2)
