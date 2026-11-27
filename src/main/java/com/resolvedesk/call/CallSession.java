package com.resolvedesk.call;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** One call to the service desk: who is calling, where the conversation is, and what was said. */
public class CallSession {
    public enum Channel {
        /** The portal's Call IT button: the caller is signed in, which verifies them. */
        BROWSER,
        /** A phone line, or the portal's simulation of one: the caller must give an employee ID and PIN. */
        PHONE
    }

    public enum Stage {
        /** Waiting for the employee ID. */
        IDENTIFY,
        /** Waiting for the PIN on the keypad. */
        PIN,
        /** Listening to the problem, asking clarifying questions. */
        PROBLEM,
        /** Reading the problem back and waiting for a yes. */
        CONFIRM,
        /** The AI specialist is working on the ticket; the caller hears it's checking. */
        WORKING,
        /** Older records only: steps were read out in one go. */
        STEPS_CHECK,
        /** Walking the caller through the steps, one at a time; waiting for them to finish the current one. */
        STEP,
        /** The caller is stuck on a step; waiting to hear what they see. */
        STUCK,
        /** All steps done; waiting to hear whether it works now. */
        FIX_CHECK,
        /** The AI specialist asked a question; waiting for the caller's answer. */
        ANSWER,
        ANYTHING_ELSE,
        TRANSFERRED,
        ENDED
    }

    public enum Speaker { CALLER, AI, SYSTEM }

    public enum Outcome { RESOLVED, TICKET_FILED, TRANSFERRED, ABANDONED }

    public record Turn(Speaker speaker, String text, Instant at) {}

    public String id;
    /** The interaction record's number, like IMS0010001. */
    public String number;
    public Channel channel;
    /** The signed-in portal user who started the call; for a simulated phone line, the tester. */
    public String startedBy;
    /** The calling device or number, for rate limits. */
    public String callerKey;
    public String claimedEmployeeId;
    public String verifiedEmployeeId;
    public String verifiedName;
    public String verifiedBy;
    public Stage stage;
    public int verifyAttempts;
    public int clarifying;
    /** What the caller has said about the current problem. */
    public List<String> problemLines = new CopyOnWriteArrayList<>();
    public String summary;
    public String details;
    public String ticket;
    public List<String> tickets = new CopyOnWriteArrayList<>();
    /** The requester steps being walked through, and the one the caller is on. */
    public List<String> steps = new CopyOnWriteArrayList<>();
    public int stepIndex;
    /** Account actions run during the call, as the requester reads them. */
    public List<String> actions = new CopyOnWriteArrayList<>();
    public Outcome outcome;
    public String transferReason;
    /** True while the AI is working and the caller's next words would be ignored. */
    public boolean busy;
    public Instant startedAt;
    public Instant endedAt;
    public boolean transcriptPurged;
    /** The last summary staff asked for, kept so the record opens with it. */
    public String summaryText;
    public Instant summaryAt;
    /** Safe to read while the call goes on: one turn is handled at a time, and readers take no lock. */
    public List<Turn> turns = new CopyOnWriteArrayList<>();

    public boolean ended() {
        return stage == Stage.ENDED || stage == Stage.TRANSFERRED;
    }

    /** The caller is expected to type on the keypad, not speak. */
    public boolean keypad() {
        return stage == Stage.PIN;
    }
}
