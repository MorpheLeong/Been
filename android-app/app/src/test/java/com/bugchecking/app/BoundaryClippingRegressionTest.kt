package com.bugchecking.app
import org.junit.Test
import org.junit.Assert.*
class BoundaryClippingRegressionTest {
 private fun segment(id:String,start:Long,end:Long,kind:SegmentKind)=JourneySegment(id,start,end,kind,if(kind==SegmentKind.STAY)MotionType.STILL else MotionType.WALKING,80,if(kind==SegmentKind.STAY)0.0 else 100.0,20,coverageSpans=if(kind==SegmentKind.STAY)emptyList() else listOf(MovementCoverageSpan("c",id,0,start,end,MovementCoverageType.OBSERVED_ROUTE,80,observedDistanceMeters=100.0)))
 @Test fun overlapMarginsPreserveOnlyLegalPrefix(){for(delta in listOf(1L,245L,77141L)){val movement=segment("m",1000,100000+delta,SegmentKind.MOVEMENT);val stay=segment("s",100000,300000,SegmentKind.STAY);val clipped=normalizeDerivedTimeline(listOf(movement,stay));val m=clipped.single{it.kind==SegmentKind.MOVEMENT};assertEquals(100000L,m.endUtcMillis);assertTrue(m.distanceMeters<=movement.distanceMeters);assertTrue(m.coverageSpans.all{it.endUtcMillis<=100000});assertEquals(stay,clipped.single{it.kind==SegmentKind.STAY})}}
 @Test fun fullyCoveredMovementIsNotCreated(){assertEquals(1,normalizeDerivedTimeline(listOf(segment("m",110000,120000,SegmentKind.MOVEMENT),segment("s",100000,300000,SegmentKind.STAY))).size)}
 @Test fun rejectedSiblingCannotConsumeAcceptedPrefix(){fun m(id:String,start:Long,end:Long)=JourneySegment(id,start,end,SegmentKind.MOVEMENT,MotionType.UNKNOWN,60,100.0,20)
 val bad=m("bad",0,100000);val good=m("good",50000,150000)
 val result=normalizeProtectedTimeline(emptyList(),listOf(bad,good)){it.id=="good"}
 assertEquals(50000L,result.single().startUtcMillis);assertEquals(150000L,result.single().endUtcMillis)
 }}
