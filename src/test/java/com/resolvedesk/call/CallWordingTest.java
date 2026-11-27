package com.resolvedesk.call;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class CallWordingTest {

    @Test
    void readBacksKeepProductNamesCapitalised() {
        assertThat(CallService.lowerFirst("Outlook repeatedly asks for password")).startsWith("Outlook");
        assertThat(CallService.lowerFirst("Okta Verify push never arrives")).startsWith("Okta");
        assertThat(CallService.lowerFirst("VPN won't connect from home")).startsWith("VPN");
        assertThat(CallService.lowerFirst("Install GlobalProtect from Company Portal")).isEqualTo("install GlobalProtect from Company Portal");
        assertThat(CallService.lowerFirst("Laptop account locked")).isEqualTo("laptop account locked");
        assertThat(CallService.lowerFirst("I can't sign in")).startsWith("I can't");
    }

    @Test
    void digitsThatCouldBeAPinNeverReachTheTranscript() {
        CallSession c = new CallSession();
        c.stage = CallSession.Stage.IDENTIFY;
        assertThat(CallService.mask(c, "It's E2030 and my PIN is 7392")).contains("E2030").doesNotContain("7392");
        c.stage = CallSession.Stage.PIN;
        assertThat(CallService.mask(c, "it's 7 3 9 2")).doesNotContain("7 3 9 2");
        c.stage = CallSession.Stage.PROBLEM;
        assertThat(CallService.mask(c, "Error 0x80070005 when I print")).contains("0x80070005");
    }

    @Test
    void ticketNumbersAndIdsAreReadOutCharacterByCharacter() {
        assertThat(VoiceClient.speakable("Your ticket is INC0010089.")).isEqualTo("Your ticket is I N C, 0 0 1 0 0 8 9.");
        assertThat(VoiceClient.speakable("It's E2030")).isEqualTo("It's E, 2 0 3 0");
        assertThat(VoiceClient.speakable("expires in 60 minutes")).isEqualTo("expires in 60 minutes");
    }
}
