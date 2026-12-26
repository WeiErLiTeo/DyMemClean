"""Offline JVM regression: compile production queue code with minimal Android stand-ins.
Run from project root: python3 tools/test_teardown.py. No device/UI actions.
"""
from pathlib import Path
import os, subprocess, tempfile, shutil

src = Path(__file__).resolve().parents[1] / 'app/src/main/java/com/dyclean/searchmid/hook'
g = (src/'GenericLifecycleTeardown.kt').read_text()

def section(a,b):
    start = g.index(a)
    return g[start:g.index(b,start)]

code = '''
import java.util.ArrayDeque
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean
class Activity(val isDestroyed:Boolean=false)
class Metrics(val widthPixels:Int=1080,val heightPixels:Int=2400)
class Resources(val displayMetrics:Metrics=Metrics())
class Rect(var isEmpty:Boolean=false)
open class View {
    companion object { const val VISIBLE=0; const val INVISIBLE=4 }
    val resources:Resources?=Resources()
    var isAttachedToWindow=false; var isShown=false; var windowVisibility=VISIBLE
    var visibility=VISIBLE; var alpha=1f
    var width=1080; var height=2400; var screenX=0; var screenY=0; var visibleRectEmpty=false
    fun getLocationOnScreen(out:IntArray){out[0]=screenX;out[1]=screenY}
    fun getGlobalVisibleRect(r:Rect):Boolean{r.isEmpty=visibleRectEmpty;return !visibleRectEmpty}
}
open class ViewGroup:View(){
    val children=mutableListOf<View>(); val childCount get()=children.size
    fun getChildAt(i:Int)=children[i]; fun removeAllViews(){children.clear()}
}
class WebView:ViewGroup()
class AdapterView<T>:ViewGroup()
object SystemClock { fun elapsedRealtimeNanos()=1L }
object Looper { var main=true; fun myLooper()=main; fun getMainLooper()=true }
object mainHandler { val posts=mutableListOf<()->Unit>(); fun post(cb:()->Unit){posts.add(cb)} }
object Harness {
    private val idleScheduled=AtomicBoolean(false)
    private val pendingTasks=ArrayDeque<TeardownTask>()
    private val tmpLoc=IntArray(2)
    private val tmpRect=Rect()
    private fun scheduleIdleSliceLocked()=Unit
    private fun isProtectedLiveView(v:View)=false
    private var touched=0
    private var lastAllowFrescoDetach=false
    private fun finishTaskStats(t:TeardownTask)=Unit
    private fun softStripSingleView(v:View,allowFrescoDetach:Boolean):SoftStripResult {touched++;lastAllowFrescoDetach=allowFrescoDetach;return SoftStripResult(true,false)}
    private fun stripDestroyedViewSafely(v:View,id:Int):Boolean {touched++;return false}
''' + section('    private const val SLICE_BUDGET_NS','    private val installed') + section('    private class TeardownTask(', '    private val idleHandler') + section('    private fun enqueueRootOnMainThread(', '    private fun scheduleIdleSliceLocked(') + section('    private fun processSliceOnMainThread()', '    private fun isRecyclerViewInstance(').replace('android.widget.AdapterView','AdapterView') + section('    private fun isOffscreenOrHidden(', '    private fun stripDestroyedViewSafely(') + '''
    private fun put(v:View, mode:CleanMode=CleanMode.SOFT_HIDDEN_TAB){enqueueRootOnMainThread(v,"page","tab",mode,0,null)}
    private fun orphan():WeakReference<View>{val v=View();put(v);return WeakReference(v)}
    private fun overflow():WeakReference<View>{val group=ViewGroup();repeat(500){group.children.add(View())};put(group);check(processSliceOnMainThread());return WeakReference(group.children.first())}
    private fun collected(ref:WeakReference<View>):Boolean { repeat(12){System.gc();Thread.sleep(10);if(ref.refersTo(null))return true};return false }
    @JvmStatic fun main(args:Array<String>){
        val failures=mutableListOf<String>()
        fun test(title:String,f:()->Boolean){pendingTasks.clear();touched=0;lastAllowFrescoDetach=false;val ok=f();println((if(ok)"PASS " else "FAIL ")+title);if(!ok)failures.add(title)}
        test("root collectable before idle"){collected(orphan())}
        test("child collectable between slices"){collected(overflow())}
        test("post does not pin root"){Looper.main=false;val ref=orphan();Looper.main=true;val ok=collected(ref);mainHandler.posts.forEach{it()};ok && pendingTasks.isEmpty()}
        test("visible again before idle"){val v=View();put(v);v.isAttachedToWindow=true;v.isShown=true;processSliceOnMainThread();touched==0}
        test("reparented after owner disappeared"){val v=View();put(v,CleanMode.HARD_DESTROY);v.isAttachedToWindow=true;processSliceOnMainThread();touched==0}
        test("hidden work still runs"){val v=View();put(v);processSliceOnMainThread();java.lang.ref.Reference.reachabilityFence(v);touched==1 && lastAllowFrescoDetach}
        test("offscreen but shown never detaches fresco"){val v=View();v.isAttachedToWindow=true;v.isShown=true;v.screenX=1200;put(v);processSliceOnMainThread();java.lang.ref.Reference.reachabilityFence(v);touched==1 && !lastAllowFrescoDetach}
        test("alpha zero fade-in while shown and onscreen is skipped"){val v=View();v.isAttachedToWindow=true;v.isShown=true;v.alpha=0f;put(v);processSliceOnMainThread();java.lang.ref.Reference.reachabilityFence(v);touched==0}
        test("alpha zero fade-in while offscreen never detaches fresco"){val v=View();v.isAttachedToWindow=true;v.isShown=true;v.alpha=0f;v.screenX=1200;put(v);processSliceOnMainThread();java.lang.ref.Reference.reachabilityFence(v);touched==1 && !lastAllowFrescoDetach}
        test("bounded and drainable"){val roots=List(1000){View()};roots.forEach{put(it)};check(pendingTasks.size<=MAX_PENDING_TASKS);while(processSliceOnMainThread()){};java.lang.ref.Reference.reachabilityFence(roots);touched==MAX_PENDING_TASKS}
        check(failures.isEmpty()){failures.joinToString()}
    }
}
'''

def compiler():
    if shutil.which('kotlinc') and shutil.which('kotlin'):
        return ['kotlinc'], ['kotlin','-cp'], ''
    cache=Path(os.environ.get('GRADLE_USER_HOME',Path.home()/'.gradle'))/'caches/modules-2/files-2.1'
    def jar(name,version,group='org.jetbrains.kotlin'):
        return str(next((cache/group/name/version).glob('*/'+name+'-'+version+'.jar')))
    std=jar('kotlin-stdlib','2.2.20')
    jars=[std,jar('kotlin-compiler-embeddable','2.2.20'),jar('kotlin-script-runtime','2.2.20'),jar('kotlin-reflect','2.2.10'),jar('kotlinx-coroutines-core-jvm','1.10.2','org.jetbrains.kotlinx'),str(next((cache/'org.jetbrains/annotations').glob('*/*/annotations-*.jar')))]
    return ['java','-Xmx384m','-cp',os.pathsep.join(jars),'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler','-no-stdlib','-no-reflect','-classpath',std],['java','-Xmx64m','-cp'],os.pathsep+std

if __name__ == '__main__':
    with tempfile.TemporaryDirectory() as tmp:
        f=Path(tmp)/'QueueTest.kt';f.write_text(code)
        cc,vm,extra=compiler();classes=str(Path(tmp)/'classes')
        subprocess.run([*cc,str(f),'-d',classes],check=True)
        raise SystemExit(subprocess.run([*vm,classes+extra,'Harness']).returncode)
