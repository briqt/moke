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

	private static final String[] TERMINATORS = { "\007", "\033\\" };

	/** Each frame in a fresh terminal: the copy callback result and the cursor must not depend on the terminator. */
	private void assertFrame(String frame, String expectedCopy) {
		for (String terminator : TERMINATORS) {
			mOutput = new MockTerminalOutput();
			withTerminalSized(80, 24).enterString("\033]" + frame + terminator);
			String label = frame + " with " + (terminator.equals("\007") ? "BEL" : "ST");
			assertEquals(label, expectedCopy == null ? Arrays.asList() : Arrays.asList(expectedCopy), mOutput.remoteClipboardPuts);
			assertEquals(label, 0, mTerminal.getCursorRow());
			assertEquals(label, 0, mTerminal.getCursorCol());
			assertEquals(label, "", mOutput.getOutputAndClear());
			// The parser is back in ground state: following text prints and a valid frame still arrives.
			enterString("ok\033]52;c;YQ==" + terminator);
			assertEquals(label, "ok", mTerminal.getScreen().getSelectedText(0, 0, 79, 0).trim());
			assertEquals(label, expectedCopy == null ? 1 : 2, mOutput.remoteClipboardPuts.size());
			assertEquals(label, "a", mOutput.remoteClipboardPuts.get(mOutput.remoteClipboardPuts.size() - 1));
		}
	}

	public void testValidFrameArrivesWithEitherTerminator() {
		assertFrame("52;c;YQ==", "a");
	}

	public void testIllegalControlInPayloadRejectsWholeFrame() {
		assertFrame("52;c;Y\000Q==", null);
		assertFrame("52;c;Y\tQ==", null);
		assertFrame("52;c;Y!Q==", null);
		for (String control : new String[] { "\001", "\b", "\n", "\013", "\f", "\r", "\016", "\017", "\037", "\177", "\u0085", "\u009b" }) {
			assertFrame("52;c;Y" + control + "Q==", null);
			assertFrame("52;c" + control + ";YQ==", null);
			assertFrame("52;" + control + "c;YQ==", null);
		}
	}

	public void testEscapeNotStartingStringTerminatorRejectsWholeFrame() {
		assertFrame("52;c;Y\033Q==", null);
		assertFrame("52;c;Y\033\000Q==", null);
	}

	public void testControlInsideCommandNumberRejectsWholeFrame() {
		assertFrame("5\0002;c;YQ==", null);
		assertFrame("5\t2;c;YQ==", null);
		assertFrame("\n52;c;YQ==", null);
		assertFrame("5\u00852;c;YQ==", null);
	}

	public void testBrokenUtf8InPayloadRejectsFrameWithoutMovingCursor() {
		for (String terminator : TERMINATORS) {
			mOutput = new MockTerminalOutput();
			withTerminalSized(80, 24).enterString("\033]52;c;Y");
			byte[] broken = { (byte) 0xE2, 'Q', '=', '=' };
			mTerminal.append(broken, broken.length);
			enterString(terminator);
			assertTrue(mOutput.remoteClipboardPuts.isEmpty());
			assertEquals(0, mTerminal.getCursorCol());
			enterString("\033]52;c;YQ==" + terminator);
			assertEquals(Arrays.asList("a"), mOutput.remoteClipboardPuts);
		}
	}

	public void testOverflowingCommandNumberIsRejectedNotWrapped() {
		assertFrame("4294967348;c;YQ==", null);
		assertFrame("2147483700;c;YQ==", null);
		assertFrame("00000000000000000052;c;YQ==", "a");
	}

	public void testCancelStillAbandonsClipboardFrame() {
		for (String cancel : new String[] { "\030", "\032" }) {
			for (String terminator : TERMINATORS) {
				mOutput = new MockTerminalOutput();
				withTerminalSized(80, 24).enterString("\033]52;c;Y" + cancel + terminator);
				enterString("\033]52;c;Y\000" + cancel + "QQ==" + terminator);
				assertTrue(mOutput.remoteClipboardPuts.isEmpty());
				enterString("\033]52;c;YQ==" + terminator);
				assertEquals(Arrays.asList("a"), mOutput.remoteClipboardPuts);
			}
		}
	}

	public void testUnpaddedBase64IsAccepted() {
		withTerminalSized(5, 2).enterString("\033]52;c;YWI\007");
		assertEquals(Arrays.asList("ab"), mOutput.remoteClipboardPuts);
	}
}
