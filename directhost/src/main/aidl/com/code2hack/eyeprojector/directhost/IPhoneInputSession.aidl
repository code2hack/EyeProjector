package com.code2hack.eyeprojector.directhost;
import com.code2hack.eyeprojector.directhost.IPhoneWakeResult;
// Captured original Session; never resolves a replacement projection.
interface IPhoneInputSession {
    boolean active();
    oneway void edge(long routeId, in byte[] typedEdge, String regionId, long word);
    oneway void wake(in byte[] directive);
    boolean acceptsPresentation(String incarnationId, long incarnationSequence, boolean hasAttempt, long attachmentAttempt);
    oneway void wakeWithResult(in byte[] directive, String incarnationId, long incarnationSequence, IPhoneWakeResult result);
}
