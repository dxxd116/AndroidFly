package dev.androidfly.chatfixture;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * A local-only chat window for exercising AndroidFly's accessibility driver.
 * It has no network permission and clicking Send only changes on-screen text.
 */
public final class Chat extends Activity {
    private LinearLayout root;
    private int sent;
    private boolean visualChat;
    private boolean visualList;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        visualChat = getIntent().getBooleanExtra("visualChat", false);
        visualList = getIntent().getBooleanExtra("visualList", false);
        showInitialScreen();
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (intent.hasExtra("visualChat") || intent.hasExtra("visualList")) {
            if (intent.hasExtra("visualChat")) {
                visualChat = intent.getBooleanExtra("visualChat", false);
                if (!intent.hasExtra("visualList")) visualList = false;
            }
            if (intent.hasExtra("visualList")) {
                visualList = intent.getBooleanExtra("visualList", false);
            }
            if (intent.getBooleanExtra("reset", false)) sent = 0;
            showInitialScreen();
            return;
        }
        if (intent.getBooleanExtra("reset", false)) {
            sent = 0;
            showInitialScreen();
        }
    }

    private void showInitialScreen() {
        if (visualChat && visualList) showVisualList();
        else if (visualChat) showVisualChat();
        else showChats();
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private void showChats() {
        getWindow().setDecorFitsSystemWindows(true);
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.WHITE);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return insets;
        });
        TextView header = new TextView(this);
        header.setText("Chats");
        header.setTextSize(21);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(18), 0, dp(18), 0);
        root.addView(header, new LinearLayout.LayoutParams(-1, dp(56)));
        Button river = new Button(this);
        river.setText("River");
        river.setAllCaps(false);
        river.setOnClickListener(view -> showChat());
        root.addView(river, new LinearLayout.LayoutParams(-1, dp(64)));
        setContentView(root);
    }

    private void showVisualList() {
        getWindow().setDecorFitsSystemWindows(false);
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.WHITE);
        root.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        root.setFocusableInTouchMode(true);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return insets;
        });

        LinearLayout toolbar = new LinearLayout(this);
        toolbar.setGravity(Gravity.CENTER_VERTICAL);
        toolbar.setPadding(dp(19), 0, dp(18), 0);
        toolbar.setBackgroundColor(Color.rgb(248, 248, 248));
        TextView heading = new TextView(this);
        heading.setText("Chats");
        heading.setTextColor(Color.rgb(34, 34, 34));
        heading.setTextSize(21);
        heading.setGravity(Gravity.CENTER_VERTICAL);
        toolbar.addView(heading, new LinearLayout.LayoutParams(0, -1, 1));
        TextView actions = new TextView(this);
        actions.setText("⌕   +");
        actions.setTextColor(Color.rgb(70, 70, 70));
        actions.setTextSize(23);
        actions.setGravity(Gravity.CENTER);
        toolbar.addView(actions, new LinearLayout.LayoutParams(dp(80), -1));
        root.addView(toolbar, new LinearLayout.LayoutParams(-1, dp(64)));

        String[] names = {"Lake", "Sky", "River", "Pine", "Field"};
        String[] previews = {"A short note", "Thanks again", "Good afternoon", "See you soon", "All set"};
        String[] times = {"09:15", "09:40", "10:05", "10:30", "11:00"};
        int[] avatarColors = {
            Color.rgb(116, 162, 186), Color.rgb(213, 153, 132), Color.rgb(114, 178, 150),
            Color.rgb(163, 151, 190), Color.rgb(215, 177, 111),
        };
        for (int i = 0; i < names.length; i++) {
            String name = names[i];
            FrameLayout holder = new FrameLayout(this);
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(16), 0, dp(16), 0);
            row.setBackgroundColor(Color.WHITE);

            View avatar = new View(this);
            GradientDrawable avatarBackground = new GradientDrawable();
            avatarBackground.setColor(avatarColors[i]);
            avatarBackground.setCornerRadius(dp(6));
            avatar.setBackground(avatarBackground);
            LinearLayout.LayoutParams avatarPosition = new LinearLayout.LayoutParams(dp(48), dp(48));
            avatarPosition.rightMargin = dp(14);
            row.addView(avatar, avatarPosition);

            LinearLayout text = new LinearLayout(this);
            text.setOrientation(LinearLayout.VERTICAL);
            text.setGravity(Gravity.CENTER_VERTICAL);
            TextView title = new TextView(this);
            title.setText(name);
            title.setTextColor(Color.rgb(30, 30, 30));
            title.setTextSize(17);
            title.setSingleLine(true);
            text.addView(title, new LinearLayout.LayoutParams(-1, dp(25)));
            TextView preview = new TextView(this);
            preview.setText(previews[i]);
            preview.setTextColor(Color.rgb(130, 130, 130));
            preview.setTextSize(13);
            preview.setSingleLine(true);
            text.addView(preview, new LinearLayout.LayoutParams(-1, dp(21)));
            row.addView(text, new LinearLayout.LayoutParams(0, -1, 1));

            TextView time = new TextView(this);
            time.setText(times[i]);
            time.setTextColor(Color.rgb(155, 155, 155));
            time.setTextSize(11);
            time.setGravity(Gravity.TOP | Gravity.END);
            time.setPadding(0, dp(16), 0, 0);
            row.addView(time, new LinearLayout.LayoutParams(dp(55), -1));
            holder.addView(row, new FrameLayout.LayoutParams(-1, -1));
            View divider = new View(this);
            divider.setBackgroundColor(Color.rgb(238, 238, 238));
            FrameLayout.LayoutParams dividerPosition = new FrameLayout.LayoutParams(-1, dp(1), Gravity.BOTTOM);
            dividerPosition.leftMargin = dp(78);
            holder.addView(divider, dividerPosition);
            holder.setOnClickListener(view -> showVisualChat(name));
            root.addView(holder, new LinearLayout.LayoutParams(-1, dp(76)));
        }

        View space = new View(this);
        space.setBackgroundColor(Color.WHITE);
        root.addView(space, new LinearLayout.LayoutParams(-1, 0, 1));

        LinearLayout tabs = new LinearLayout(this);
        tabs.setOrientation(LinearLayout.HORIZONTAL);
        tabs.setBackgroundColor(Color.rgb(248, 248, 248));
        String[] tabNames = {"Chats", "Contacts", "Discover", "Me"};
        String[] tabIcons = {"●", "♙", "◉", "○"};
        for (int i = 0; i < tabNames.length; i++) {
            int color = i == 0 ? Color.rgb(7, 180, 90) : Color.rgb(110, 110, 110);
            LinearLayout item = new LinearLayout(this);
            item.setOrientation(LinearLayout.VERTICAL);
            item.setGravity(Gravity.CENTER);
            TextView icon = new TextView(this);
            icon.setText(tabIcons[i]);
            icon.setTextColor(color);
            icon.setTextSize(21);
            icon.setGravity(Gravity.CENTER);
            item.addView(icon, new LinearLayout.LayoutParams(-1, dp(29)));
            TextView label = new TextView(this);
            label.setText(tabNames[i]);
            label.setTextColor(color);
            label.setTextSize(12);
            label.setGravity(Gravity.CENTER);
            item.addView(label, new LinearLayout.LayoutParams(-1, dp(20)));
            tabs.addView(item, new LinearLayout.LayoutParams(0, -1, 1));
        }
        root.addView(tabs, new LinearLayout.LayoutParams(-1, dp(64)));
        setContentView(root);
        root.requestFocus();
    }

    private void showVisualChat() {
        showVisualChat("River");
    }

    private void showVisualChat(String recipient) {
        getWindow().setDecorFitsSystemWindows(false);
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.WHITE);
        root.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        root.setFocusableInTouchMode(true);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            Insets ime = insets.getInsets(WindowInsets.Type.ime());
            view.setPadding(bars.left, bars.top, bars.right, Math.max(bars.bottom, ime.bottom));
            return insets;
        });

        TextView header = new TextView(this);
        header.setText(recipient);
        header.setTextColor(Color.BLACK);
        header.setTextSize(20);
        header.setGravity(Gravity.CENTER);
        root.addView(header, new LinearLayout.LayoutParams(-1, dp(56)));

        LinearLayout messages = new LinearLayout(this);
        messages.setOrientation(LinearLayout.VERTICAL);
        messages.setPadding(dp(18), dp(16), dp(18), dp(16));
        root.addView(messages, new LinearLayout.LayoutParams(-1, 0, 1));
        TextView count = new TextView(this);
        count.setTextColor(Color.DKGRAY);
        count.setTextSize(15);
        count.setText("Sent count " + sent);
        messages.addView(count);
        TextView last = new TextView(this);
        last.setTextColor(Color.DKGRAY);
        last.setTextSize(15);
        last.setText("No message sent");
        messages.addView(last);

        LinearLayout compose = new LinearLayout(this);
        compose.setOrientation(LinearLayout.HORIZONTAL);
        compose.setGravity(Gravity.CENTER_VERTICAL);
        compose.setBackgroundColor(Color.rgb(247, 247, 247));
        compose.setPadding(0, dp(6), 0, dp(6));

        TextView voice = new TextView(this);
        voice.setText("◉");
        voice.setTextColor(Color.DKGRAY);
        voice.setTextSize(24);
        voice.setGravity(Gravity.CENTER);
        compose.addView(voice, new LinearLayout.LayoutParams(0, dp(48), 11));

        EditText editor = new EditText(this);
        editor.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        editor.setSingleLine(false);
        editor.setMinLines(1);
        editor.setMaxLines(3);
        editor.setImeOptions(EditorInfo.IME_ACTION_NONE | EditorInfo.IME_FLAG_NO_ENTER_ACTION);
        editor.setShowSoftInputOnFocus(true);
        editor.setTextColor(Color.BLACK);
        editor.setTextSize(17);
        editor.setPadding(dp(10), dp(4), dp(10), dp(4));
        GradientDrawable editorBackground = new GradientDrawable();
        editorBackground.setColor(Color.WHITE);
        editorBackground.setCornerRadius(dp(6));
        editor.setBackground(editorBackground);
        compose.addView(editor, new LinearLayout.LayoutParams(0, dp(48), 64));

        TextView emoji = new TextView(this);
        emoji.setText("☺");
        emoji.setTextColor(Color.DKGRAY);
        emoji.setTextSize(24);
        emoji.setGravity(Gravity.CENTER);
        compose.addView(emoji, new LinearLayout.LayoutParams(0, dp(48), 10));

        FrameLayout right = new FrameLayout(this);
        TextView more = new TextView(this);
        more.setText("⊕");
        more.setTextColor(Color.DKGRAY);
        more.setTextSize(26);
        more.setGravity(Gravity.CENTER);
        right.addView(more, new FrameLayout.LayoutParams(-1, -1));

        TextView send = new TextView(this);
        send.setText("发送");
        send.setTextColor(Color.WHITE);
        send.setTextSize(14);
        send.setGravity(Gravity.CENTER);
        send.setFocusable(false);
        send.setVisibility(View.GONE);
        GradientDrawable sendBackground = new GradientDrawable();
        sendBackground.setColor(Color.rgb(7, 193, 96));
        sendBackground.setCornerRadius(dp(5));
        send.setBackground(sendBackground);
        FrameLayout.LayoutParams sendPosition = new FrameLayout.LayoutParams(-1, dp(40), Gravity.CENTER);
        sendPosition.setMargins(dp(3), 0, dp(6), 0);
        right.addView(send, sendPosition);
        compose.addView(right, new LinearLayout.LayoutParams(0, dp(48), 15));
        root.addView(compose, new LinearLayout.LayoutParams(-1, -2));

        editor.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence text, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence text, int start, int before, int count) {
                boolean hasText = text.length() > 0;
                send.setVisibility(hasText ? View.VISIBLE : View.GONE);
                more.setVisibility(hasText ? View.GONE : View.VISIBLE);
            }
            @Override public void afterTextChanged(Editable text) {}
        });
        send.setOnClickListener(view -> {
            String text = editor.getText().toString();
            if (text.isEmpty()) return;
            sent++;
            count.setText("Sent count " + sent);
            last.setText("Last sent " + text);
            editor.setText("");
            editor.requestFocus();
        });
        setContentView(root);
        root.requestFocus();
    }

    private void showChat() {
        root.removeAllViews();
        TextView header = new TextView(this);
        header.setText("River");
        header.setTextSize(20);
        header.setGravity(Gravity.CENTER);
        root.addView(header, new LinearLayout.LayoutParams(-1, dp(56)));

        LinearLayout messages = new LinearLayout(this);
        messages.setOrientation(LinearLayout.VERTICAL);
        messages.setPadding(dp(18), dp(16), dp(18), dp(16));
        root.addView(messages, new LinearLayout.LayoutParams(-1, 0, 1));
        TextView count = new TextView(this);
        count.setTextSize(16);
        count.setText("Sent count " + sent);
        messages.addView(count);
        TextView last = new TextView(this);
        last.setTextSize(16);
        last.setText("No message sent");
        messages.addView(last);

        LinearLayout compose = new LinearLayout(this);
        compose.setGravity(Gravity.CENTER_VERTICAL);
        compose.setPadding(dp(8), dp(4), dp(8), dp(4));
        EditText editor = new EditText(this);
        editor.setHint("Message");
        editor.setSingleLine(false);
        editor.setMinLines(1);
        editor.setMaxLines(3);
        editor.setShowSoftInputOnFocus(false);
        compose.addView(editor, new LinearLayout.LayoutParams(0, dp(56), 1));
        Button send = new Button(this);
        send.setText("Send");
        send.setAllCaps(false);
        send.setEnabled(false);
        compose.addView(send, new LinearLayout.LayoutParams(dp(88), dp(56)));
        root.addView(compose, new LinearLayout.LayoutParams(-1, dp(72)));

        editor.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence text, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence text, int start, int before, int count) {
                send.setEnabled(text.toString().trim().length() > 0);
            }
            @Override public void afterTextChanged(Editable text) {}
        });
        send.setOnClickListener(view -> {
            String text = editor.getText().toString();
            if (text.trim().isEmpty()) return;
            sent++;
            count.setText("Sent count " + sent);
            last.setText("Last sent " + text);
            editor.setText("");
        });
        setContentView(root);
    }
}
