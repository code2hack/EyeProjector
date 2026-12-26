package com.code2hack.eyeprojector.directrg

import android.content.Context
import android.graphics.Canvas
import android.os.SystemClock
import com.code2hack.eyeprojector.protocol.*
import org.junit.Assert.*
import org.junit.Test

/** Actual native adapter/recognizer and overlay/model; OS acquisition/Canvas are host boundaries. */
class CoordinateModeRenderingTest {
    @Test fun rawShortOnceLongNoopAndOemSummariesNeverDoubleAdvance() {
        val context=Context();val session=Any();var cycles=0
        val input=NativeFunctionInput(context,{session},{assertSame(session,it);cycles++})
        input.start();val source=Any();input.rawSourceAvailable(source)
        input.rawEdge(source,1,true,1000,input.captureRawOriginal())
        context.report("com.android.action.ACTION_SPRITE_BUTTON_CLICK")
        input.rawEdge(source,1,false,1100,null)
        context.report("com.android.action.ACTION_SPRITE_BUTTON_CLICK")
        input.rawEdge(source,1,false,1100,null)
        assertEquals(1,cycles)
        input.rawEdge(source,2,true,2000,input.captureRawOriginal())
        context.report("com.android.action.ACTION_SPRITE_BUTTON_LONG_PRESS")
        input.rawEdge(source,2,false,3000,null)
        assertEquals(1,cycles)
        input.rawEdge(source,3,true,4000,input.captureRawOriginal());input.rawSourceLost(source)
        input.rawEdge(source,3,false,4050,null);context.report("com.android.action.ACTION_SPRITE_BUTTON_CLICK");assertEquals(1,cycles)
        input.stop();assertTrue(context.receivers.isEmpty())
    }
    @Test fun rawCaptureCannotActAfterSessionReplacementOrCancellation() {
        val context=Context();var session:Any=Any();var cycles=0
        val input=NativeFunctionInput(context,{session},{cycles++});input.start();val source=Any();input.rawSourceAvailable(source)
        val captured=input.captureRawOriginal();input.rawEdge(source,1,true,1000,captured)
        session=Any();input.rawEdge(source,1,false,1010,null);assertEquals(0,cycles)
        val retired=input.captureRawOriginal()!!;retired.discard()
        input.rawEdge(source,2,true,2000,retired);input.rawEdge(source,2,false,2010,null);assertEquals(0,cycles)
    }
    @Test fun fallbackEdgesAndCompletedDoubleDescribeTwoShortsNotThree() {
        var now=1000L;var owner:Any?=Any();var cycles=0
        data class Job(val run:()->Unit,var canceled:Boolean=false)
        val jobs=mutableListOf<Job>()
        val input=FunctionGestureRecognizer({now},{owner},{_,action->
            val job=Job(action);jobs.add(job);{job.canceled=true}
        },{cycles++})
        input.accept(FunctionGestureRecognizer.Report.DOWN);now=1020;input.accept(FunctionGestureRecognizer.Report.UP)
        input.accept(FunctionGestureRecognizer.Report.CLICK);input.accept(FunctionGestureRecognizer.Report.DOUBLE)
        now=1600;jobs.toList().filterNot{it.canceled}.forEach{it.run()};assertEquals(2,cycles)
        input.accept(FunctionGestureRecognizer.Report.DOUBLE);assertEquals(2,cycles)
        now=2200;input.accept(FunctionGestureRecognizer.Report.DOWN);input.accept(FunctionGestureRecognizer.Report.LONG)
        now=4000;jobs.toList().filterNot{it.canceled}.forEach{it.run()};assertEquals(2,cycles)
    }
    @Test fun anchorPositionIsBothVisibleAndPublishedPointerWithoutHeadFreshness() {
        val pointer=PointerOverlay(Context());pointer.bounds(100f,50f,580f,690f,0)
        val state=CoordinateAnchorState("app",AnchorInteractionMode.ANCHOR,listOf(AnchorPosition(120.0,230.0)),0)
        pointer.coordinateState(state,Geometry(480,640),true)
        assertEquals(PointerPosition(220f,280f,true),pointer.position)
        val pinned=Canvas();pointer.onDraw(pinned)
        assertEquals(Triple(220f,280f,16f),pinned.circles.first())
        assertTrue(pinned.circles.all { it.first==220f && it.second==280f })
        assertTrue(pinned.labels.isEmpty())
        assertEquals(pointer.position,pointer.inputSnapshot());assertEquals(pointer.position,pointer.inputPosition())
        assertEquals(Long.MAX_VALUE,pointer.expiresAtNs);assertTrue(pointer.anchorMode)
        pointer.reverseHeadMotion(true)
        assertEquals(PointerPosition(220f,280f,true),pointer.position)
        assertEquals(pointer.position,pointer.inputSnapshot());assertEquals(pointer.position,pointer.inputPosition())
        pointer.reverseHeadMotion(false)
        assertEquals(PointerPosition(220f,280f,true),pointer.position)
        pointer.coordinateState(state,Geometry(480,640),false);assertFalse(pointer.anchorMode)
    }
    @Test fun settingsDrawAllPositionsInCreationOrderAndNormalClearsThem() {
        val pointer=PointerOverlay(Context());pointer.bounds(100f,50f,340f,370f,0)
        val state=CoordinateAnchorState("app",AnchorInteractionMode.ANCHOR_SETTINGS,
            listOf(AnchorPosition(10.0,20.0),AnchorPosition(70.0,80.0)))
        pointer.coordinateState(state,Geometry(480,640),true)
        val settings=Canvas();pointer.onDraw(settings);assertEquals(listOf("1","2"),settings.labels)
        assertEquals(listOf(105f to 60f,135f to 90f),settings.labelCenters)
        assertEquals(listOf(Triple(105f,60f,16f),Triple(135f,90f,16f)),settings.circles.filter { it.third==16f }.distinct())
        assertEquals(Triple(220f,210f,6f),settings.circles[settings.circles.size-2])
        assertFalse(pointer.anchorMode)
        pointer.coordinateState(state.copy(mode=AnchorInteractionMode.NORMAL),Geometry(480,640),true)
        val normal=Canvas();pointer.onDraw(normal);assertTrue(normal.labels.isEmpty())
        assertEquals(6f,normal.circles.maxOf { it.third })
    }
    @Test fun headCursorMovesIndependentlyOfSavedMarkersAndPinnedCoordinates() {
        val pointer=PointerOverlay(Context());pointer.bounds(0f,0f,480f,640f,0)
        val geometry=Geometry(480,640)
        val settings=CoordinateAnchorState("app",AnchorInteractionMode.ANCHOR_SETTINGS,listOf(AnchorPosition(60.0,100.0)))
        val oldTime=SystemClock.nowMs
        try {
            pointer.start()
            val source=PointerOverlay::class.java.getDeclaredField("source").apply { isAccessible=true }
                .get(pointer) as SensorHeadPoseSource
            val sample=checkNotNull(source.consumer)
            sample(RotationSample(SystemClock.elapsedRealtimeNanos(),0f,0f,0f,1f))
            pointer.coordinateState(settings,geometry,true)
            val before=pointer.position
            SystemClock.nowMs+=20
            sample(RotationSample(SystemClock.elapsedRealtimeNanos(),0f,0.1f,0f,1f))
            SystemClock.nowMs+=60
            val moved=pointer.inputPosition()
            assertNotEquals(before,moved)
            val canvas=Canvas();pointer.onDraw(canvas)
            assertEquals(Triple(60f,100f,16f),canvas.circles.first())
            assertEquals(Triple(moved.x,moved.y,6f),canvas.circles[canvas.circles.size-2])
            pointer.coordinateState(settings.copy(mode=AnchorInteractionMode.ANCHOR,selectedIndex=0),geometry,true)
            SystemClock.nowMs+=20
            sample(RotationSample(SystemClock.elapsedRealtimeNanos(),0f,0.2f,0f,1f))
            SystemClock.nowMs+=60
            assertEquals(PointerPosition(60f,100f,true),pointer.inputPosition())
            pointer.coordinateState(settings,geometry,true)
            assertNotEquals(moved,pointer.inputPosition())
            assertEquals(listOf(AnchorPosition(60.0,100.0)),settings.positions)
        } finally { pointer.stop();SystemClock.nowMs=oldTime }
    }
}
