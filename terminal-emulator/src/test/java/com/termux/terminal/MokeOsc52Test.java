package com.termux.terminal;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;

/**
 * [moke] OSC 52 remote clipboard writes: complete writes reach the client; queries, malformed and oversized
 * frames are dropped whole and never leak onto the screen.
 */
public class MokeOsc52Test extends TerminalTestCase {

	private static String b64(String text) {
		return Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
	}

	private static String repeat(char c, int n) {
		char[] chars = new char[n];
		Arrays.fill(chars, c);
		return new String(chars);
	}

	public void testWriteWithClipboardSelection() {
		withTerminalSized(5, 2).enterString("\033]52;c;" + b64("Hello, 世界") + "\007");
		assertEquals(Arrays.asList("Hello, 世界"), mOutput.remoteClipboardPuts);
		assertTrue(mOutput.clipboardPuts.isEmpty());
		assertLinesAre("     ", "     ");
	}

	public void testWriteWithEmptySelectionAndStringTerminator() {
		withTerminalSized(5, 2).enterString("\033]52;;" + b64("abc") + "\033\\");
		assertEquals(Arrays.asList("abc"), mOutput.remoteClipboardPuts);
	}

	public void testLargeWriteBeyondGenericOscLimitArrives() {
		String text = repeat('x', 10 * 1024);
		withTerminalSized(5, 2).enterString("\033]52;c;" + b64(text) + "\007ok");
		assertEquals(Arrays.asList(text), mOutput.remoteClipboardPuts);
		assertLinesAre("ok   ", "     ");
	}

	public void testOversizedWriteIsDroppedWithoutLeaking() {
		String encoded = repeat('A', TerminalEmulator.MAX_OSC52_STRING_LENGTH + 4);
		withTerminalSized(5, 2).enterString("\033]52;c;" + encoded + "\007ok");
		assertTrue(mOutput.remoteClipboardPuts.isEmpty());
		assertLinesAre("ok   ", "     ");
	}

	public void testOversizedGenericOscIsDroppedWithoutLeaking() {
		withTerminalSized(5, 2).enterString("\033]2;" + repeat('t', 9000) + "\007ok");
		assertTrue(mOutput.titleChanges.isEmpty());
		assertLinesAre("ok   ", "     ");
	}

	public void testQueryIsNeverAnswered() {
		withTerminalSized(5, 2).enterString("\033]52;c;?\007");
		assertTrue(mOutput.remoteClipboardPuts.isEmpty());
		assertEquals("", mOutput.getOutputAndClear());
	}

	public void testMalformedFramesAreDropped() {
		withTerminalSized(5, 2);
		enterString("\033]52;c;@@@@\007");
		enterString("\033]52;c;\007");
		enterString("\033]52;" + b64("no selection separator") + "\007");
		enterString("\033]52;C;" + b64("bad selection") + "\007");
		// 0xFF is not valid UTF-8.
		enterString("\033]52;c;" + Base64.getEncoder().encodeToString(new byte[] { 'a', (byte) 0xFF }) + "\007");
		assertTrue(mOutput.remoteClipboardPuts.isEmpty());
		assertLinesAre("     ", "     ");
	}

	public void testUnpaddedBase64IsAccepted() {
		withTerminalSized(5, 2).enterString("\033]52;c;YWI\007");
		assertEquals(Arrays.asList("ab"), mOutput.remoteClipboardPuts);
	}
}
