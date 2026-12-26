"""JVM tests of the foreground policy. Run with python3 tools/test_budget.py."""
from pathlib import Path
import subprocess,tempfile,os
here=Path(__file__).resolve().parent
src=here.parent/'app/src/main/java/com/dyclean/searchmid/hook/ForegroundBudget.kt'
assert src.is_file(), 'no PSS budget policy: foreground work is still unconditional'
from test_teardown import compiler
with tempfile.TemporaryDirectory() as tmp:
    test=Path(tmp)/'BudgetCheck.kt'
    test.write_text('''package com.dyclean.searchmid.hook
fun main(){
    val b=ForegroundBudget()
    fun yes(t:Long,mb:Long)=b.request(t*1000,mb*1024)
    check(!yes(0,950) && !yes(15,1080) && !yes(30,999))
    check(!yes(45,1100) && yes(60,1100))
    check(!yes(75,1250) && !yes(105,1200) && yes(120,1200))
    check(!yes(135,1200) && !yes(180,1200) && yes(240,1200))
    check(!yes(255,980) && !yes(270,1200) && yes(300,1200))
    check(!yes(315,1010) && !yes(360,1080) && !yes(375,0) && !yes(390,1080))
    check(!yes(480,1090))
    val cold=ForegroundBudget()
    check(!cold.request(1,1150L*1024) && cold.request(2,1150L*1024+1))
    check(ForegroundBudget.parse(sequenceOf("Pss_Anon: 9000 kB","Pss: 2048 kB","SwapPss: 30 kB"))==Pair(2048L,30L))
    check(ForegroundBudget.parse(sequenceOf("Pss: 0 kB"))==null)
    check(ForegroundBudget.parse(sequenceOf("Pss: 2048 kB"))==Pair(2048L,-1L))
    check(ForegroundBudget.parse(sequenceOf("SwapPss: 1024 kB"))==null)
    println("PASS pressure, threshold precision, cooldown, sustained pressure, baseline recovery, stale sample, missing data, swap separation")
}
''')
    cc,vm,extra=compiler();classes=str(Path(tmp)/'classes')
    subprocess.run([*cc,str(src),str(test),'-d',classes],check=True)
    subprocess.run([*vm,classes+extra,'com.dyclean.searchmid.hook.BudgetCheckKt'],check=True)
