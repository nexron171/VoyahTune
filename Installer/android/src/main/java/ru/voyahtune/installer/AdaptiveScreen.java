package ru.voyahtune.installer;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.core.view.ViewCompat;
import androidx.window.layout.FoldingFeature;

import java.util.EnumMap;

import ru.voyahtune.installer.UsbWorkflow.Progress;
import ru.voyahtune.installer.UsbWorkflow.Status;
import ru.voyahtune.installer.UsbWorkflow.Step;

final class AdaptiveScreen extends FrameLayout {
    private static final int BACKGROUND = Color.rgb(16, 22, 28);
    private static final int SURFACE = Color.rgb(24, 33, 41);
    private static final int OUTLINE = Color.rgb(53, 69, 82);
    private static final int TEXT = Color.rgb(243, 247, 250);
    private static final int MUTED = Color.rgb(176, 191, 202);
    private static final int ACCENT = Color.rgb(128, 223, 201);
    private static final int ERROR = Color.rgb(255, 170, 161);

    private final ScrollView workflowScroll;
    private final ScrollView diagnosticScroll;
    private final LinearLayout workflowColumn;
    private final LinearLayout diagnosticColumn;
    private final LinearLayout diagnosticCard;

    private final TextView stepTitle;
    private final TextView stepMessage;
    private final Button primaryButton;
    private final Button stopButton;
    private final Button catalogButton;
    private final TextView deviceLabel;
    private final TextView notice;
    private final EnumMap<Step, TextView> stepRows = new EnumMap<>(Step.class);
    private FoldingFeature fold;

    AdaptiveScreen(Context context, Runnable primaryAction, Runnable stopAction, Runnable catalogAction,
                   boolean rehearsesInstallation) {
        super(context);
        setBackgroundColor(BACKGROUND);

        workflowColumn = column();
        diagnosticColumn = column();
        workflowScroll = scrollPane(workflowColumn);
        diagnosticScroll = scrollPane(diagnosticColumn);
        diagnosticScroll.setVisibility(GONE);

        var title = text(context.getString(R.string.app_name), 32, TEXT, true);
        ViewCompat.setAccessibilityHeading(title, true);
        addRow(workflowColumn, title, 0);
        addRow(workflowColumn, text("Проверка соединения с головным устройством", 16, MUTED, false), 6);

        var stepCard = card();
        addRow(workflowColumn, stepCard, 24);

        stepTitle = text("", 22, TEXT, true);
        stepTitle.setAccessibilityLiveRegion(ACCESSIBILITY_LIVE_REGION_POLITE);
        stepMessage = text("", 16, MUTED, false);
        primaryButton = button(true);
        primaryButton.setOnClickListener(view -> primaryAction.run());
        stopButton = button(false);
        stopButton.setText("Остановить и вернуться к началу");
        stopButton.setOnClickListener(view -> stopAction.run());
        catalogButton = button(false);
        catalogButton.setText("Каталог релизов");
        catalogButton.setOnClickListener(view -> catalogAction.run());

        addRow(stepCard, stepTitle, 0);
        addRow(stepCard, stepMessage, 10);
        addRow(stepCard, primaryButton, 20);
        addRow(stepCard, stopButton, 8);
        addRow(stepCard, catalogButton, 8);

        diagnosticCard = card();
        addRow(workflowColumn, diagnosticCard, 16);
        addRow(diagnosticCard, text("Диагностика", 20, TEXT, true), 0);

        deviceLabel = text("", 16, TEXT, true);
        notice = text("", 15, MUTED, false);
        notice.setAccessibilityLiveRegion(ACCESSIBILITY_LIVE_REGION_POLITE);
        addRow(diagnosticCard, deviceLabel, 12);
        addRow(diagnosticCard, notice, 8);
        for (Step step : Step.values()) {
            if (step != Step.COMPLETE && (step != Step.TEST_PACKAGE || rehearsesInstallation)) {
                var row = text("", 15, MUTED, false);
                addRow(diagnosticCard, row, stepRows.isEmpty() ? 16 : 8);
                stepRows.put(step, row);
            }
        }
    }

    void showStep(String title, String message, String action, boolean busy, boolean canStop) {
        stepTitle.setText(title);
        stepMessage.setText(message);
        primaryButton.setText(action);
        primaryButton.setEnabled(!busy);
        primaryButton.setAlpha(busy ? 0.6f : 1f);
        stopButton.setVisibility(canStop ? VISIBLE : GONE);
    }

    void showProgress(Progress progress, String connectionStatus, boolean showCatalog) {
        String device = progress.model().isEmpty() ? "Модель ГУ пока не определена" : progress.model();
        if (!progress.androidVersion().isEmpty()) {
            device += " · Android " + progress.androidVersion();
        }
        deviceLabel.setText(device);
        notice.setText(connectionStatus == null ? progress.message() : connectionStatus);
        notice.setTextColor(progress.status() == Status.FAILED && connectionStatus == null ? ERROR : MUTED);
        catalogButton.setVisibility(showCatalog ? VISIBLE : GONE);

        for (var entry : stepRows.entrySet()) {
            Step step = entry.getKey();
            TextView row = entry.getValue();
            Status status = progress.statusOf(step);
            row.setText(step.label + " · " + status.label);
            row.setTextColor(switch (status) {
                case DONE, RUNNING -> ACCENT;
                case FAILED -> ERROR;
                default -> MUTED;
            });
        }
    }

    void setFold(FoldingFeature fold) {
        this.fold = fold;
        post(this::adapt);
    }

    @Override
    protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        super.onSizeChanged(width, height, oldWidth, oldHeight);
        post(this::adapt);
    }

    private void adapt() {
        int width = getWidth();
        int height = getHeight();
        if (width <= 0 || height <= 0) {
            return;
        }

        Rect workflow = new Rect(0, 0, width, height);
        Rect diagnostics = new Rect();
        if (fold != null && (fold.isSeparating() || fold.getOcclusionType() == FoldingFeature.OcclusionType.FULL)) {
            int[] location = new int[2];
            getLocationInWindow(location);
            Rect hinge = new Rect(fold.getBounds());
            hinge.offset(-location[0], -location[1]);

            if (fold.getOrientation() == FoldingFeature.Orientation.VERTICAL && hinge.left > 0 && hinge.right < width) {
                workflow.right = hinge.left;
                diagnostics.set(hinge.right, 0, width, height);
            } else if (fold.getOrientation() == FoldingFeature.Orientation.HORIZONTAL && hinge.top > 0 && hinge.bottom < height) {
                workflow.bottom = hinge.top;
                diagnostics.set(0, hinge.bottom, width, height);
            }
        }

        if (diagnostics.isEmpty()) {
            int contentWidth = Math.min(width, width >= dp(600) ? dp(1040) : dp(560));
            int margin = (width - contentWidth) / 2;
            workflow.left = margin;
            workflow.right = width - margin;
            if (width >= dp(600)) {
                int divider = margin + contentWidth * 55 / 100;
                workflow.right = divider;
                diagnostics.set(divider, 0, width - margin, height);
            }
        }

        boolean split = !diagnostics.isEmpty();
        LinearLayout destination = split ? diagnosticColumn : workflowColumn;
        if (diagnosticCard.getParent() != destination) {
            ((ViewGroup) diagnosticCard.getParent()).removeView(diagnosticCard);
            addRow(destination, diagnosticCard, split ? 0 : 16);
        }

        place(workflowScroll, workflow);
        if (split) {
            place(diagnosticScroll, diagnostics);
        }
        diagnosticScroll.setVisibility(split ? VISIBLE : GONE);
    }

    private void place(View view, Rect region) {
        var current = (FrameLayout.LayoutParams) view.getLayoutParams();
        if (current.width != region.width() || current.height != region.height()
                || current.leftMargin != region.left || current.topMargin != region.top) {
            var next = new FrameLayout.LayoutParams(region.width(), region.height(), Gravity.TOP | Gravity.LEFT);
            next.leftMargin = region.left;
            next.topMargin = region.top;
            view.setLayoutParams(next);
        }
    }

    private ScrollView scrollPane(LinearLayout content) {
        var pane = new ScrollView(getContext());
        pane.setFillViewport(true);
        pane.setClipToPadding(false);
        pane.setPadding(dp(16), dp(18), dp(16), dp(20));
        pane.addView(content, new ScrollView.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        addView(pane, new FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        return pane;
    }

    private LinearLayout card() {
        var card = column();
        card.setBackground(shape(SURFACE, OUTLINE));
        card.setPadding(dp(18), dp(18), dp(18), dp(18));
        return card;
    }

    private LinearLayout column() {
        var column = new LinearLayout(getContext());
        column.setOrientation(LinearLayout.VERTICAL);
        return column;
    }

    private void addRow(LinearLayout column, View view, int topMargin) {
        var params = new LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(topMargin);
        column.addView(view, params);
    }

    private TextView text(String value, int size, int color, boolean emphasized) {
        var view = new TextView(getContext());
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        view.setTypeface(Typeface.create(emphasized ? "sans-serif-medium" : "sans-serif", Typeface.NORMAL));
        return view;
    }

    private Button button(boolean primary) {
        var button = new Button(getContext());
        button.setAllCaps(false);
        button.setTextSize(15);
        button.setTextColor(primary ? BACKGROUND : TEXT);
        button.setMinHeight(dp(52));
        button.setPadding(dp(14), dp(10), dp(14), dp(10));
        GradientDrawable background = shape(primary ? ACCENT : SURFACE, primary ? ACCENT : OUTLINE);
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(0x3010161C), background, null));
        return button;
    }

    private GradientDrawable shape(int fill, int stroke) {
        var background = new GradientDrawable();
        background.setColor(fill);
        background.setCornerRadius(dp(18));
        background.setStroke(dp(1), stroke);
        return background;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
