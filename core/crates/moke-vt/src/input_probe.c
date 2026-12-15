// Copyright (C) 2026 briqt
// SPDX-License-Identifier: GPL-3.0-or-later

#include <ghostty/vt.h>

bool vt_probe_input(GhosttyTerminal t, unsigned i, uint8_t *out, size_t cap, size_t *len) {
    const GhosttyKey keys[] = {GHOSTTY_KEY_ARROW_UP, GHOSTTY_KEY_ARROW_UP,
        GHOSTTY_KEY_HOME, GHOSTTY_KEY_F1, GHOSTTY_KEY_ENTER, GHOSTTY_KEY_BACKSPACE};
    if (i < sizeof(keys) / sizeof(keys[0])) {
        GhosttyKeyEncoder enc = NULL;
        GhosttyKeyEvent e = NULL;
        bool ok = !ghostty_key_encoder_new(NULL, &enc) && !ghostty_key_event_new(NULL, &e)
            && !ghostty_key_encoder_set_from_terminal(enc, t)
            && !ghostty_key_event_set_action(e, GHOSTTY_KEY_ACTION_PRESS)
            && !ghostty_key_event_set_key(e, keys[i])
            && !ghostty_key_event_set_mods(e, i == 1 ? GHOSTTY_MODS_SHIFT : 0)
            && !ghostty_key_encoder_encode(enc, e, out, cap, len);
        ghostty_key_event_free(e);
        ghostty_key_encoder_free(enc);
        return ok;
    }
    GhosttyMouseEncoder enc = NULL;
    GhosttyMouseEvent e = NULL;
    GhosttyMouseEncoderSize size = GHOSTTY_INIT_SIZED(GhosttyMouseEncoderSize);
    size.screen_width = 160;
    size.screen_height = 80;
    size.cell_width = 8;
    size.cell_height = 16;
    bool ok = !ghostty_mouse_encoder_new(NULL, &enc) && !ghostty_mouse_event_new(NULL, &e)
        && !ghostty_mouse_encoder_set_from_terminal(enc, t)
        && !ghostty_mouse_encoder_set(enc, GHOSTTY_MOUSE_ENCODER_OPT_SIZE, &size)
        && !ghostty_mouse_event_set_position(e, (GhosttyMousePosition){20,24})
        && !ghostty_mouse_event_set_button(e, i == 8 ? GHOSTTY_MOUSE_BUTTON_FOUR : GHOSTTY_MOUSE_BUTTON_LEFT)
        && !ghostty_mouse_event_set_action(e, i == 7 ? GHOSTTY_MOUSE_ACTION_RELEASE : GHOSTTY_MOUSE_ACTION_PRESS)
        && !ghostty_mouse_encoder_encode(enc, e, out, cap, len);
    ghostty_mouse_event_free(e);
    ghostty_mouse_encoder_free(enc);
    return ok;
}
