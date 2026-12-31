namespace TrackFerry.CoreBridge.Models;

public enum SpeakerSleepPhase { Idle, Active, Stopping, Failed }

public enum SpeakerSleepResult { Ok, Unsupported, Conflict, DeviceOff, NoDevice, Forbidden, Unconfirmed }

public sealed record SpeakerSleepTimer(SpeakerSleepPhase Phase, long ServerNowMs, long DeadlineMs, string Revision, string? Message = null);

public sealed record SpeakerSleepReply(SpeakerSleepResult Result, SpeakerSleepTimer? Timer = null)
{
    internal SpeakerSleepReply CheckWrite(int minutes, string expectedRevision)
    {
        if (Result == SpeakerSleepResult.Unsupported) return new(SpeakerSleepResult.Unconfirmed);
        if (Result != SpeakerSleepResult.Ok) return this;
        var confirmed = minutes == 0
            ? Timer is { Phase: SpeakerSleepPhase.Idle, DeadlineMs: 0, Revision: "0" }
            : Timer is { Phase: SpeakerSleepPhase.Active, DeadlineMs: > 0, Revision: not "0" } timer &&
                !string.IsNullOrWhiteSpace(timer.Revision) && timer.Revision != expectedRevision;
        return confirmed ? this : new(SpeakerSleepResult.Unconfirmed);
    }
}
