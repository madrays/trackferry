namespace TrackFerry.CoreBridge.Models;

public enum SpeakerSleepPhase { Idle, Active, Stopping, Failed }

public enum SpeakerSleepResult { Ok, Unsupported, Conflict, DeviceOff, NoDevice, Forbidden, Unconfirmed }

public sealed record SpeakerSleepTimer(SpeakerSleepPhase Phase, long ServerNowMs, long DeadlineMs, string Revision, string? Message = null);

public sealed record SpeakerSleepReply(SpeakerSleepResult Result, SpeakerSleepTimer? Timer = null);
