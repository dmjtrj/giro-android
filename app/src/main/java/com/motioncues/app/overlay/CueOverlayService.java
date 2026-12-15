package com.motioncues.app.overlay;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.input.InputManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.view.Display;
import android.view.WindowManager;

import androidx.core.content.ContextCompat;

import com.motioncues.app.MainActivity;
import com.motioncues.app.R;
import com.motioncues.app.haptics.HapticEffect;
import com.motioncues.app.haptics.Haptics;
import com.motioncues.app.motion.MotionEngine;
import com.motioncues.app.settings.AppSettings;
import com.motioncues.app.tile.CueTileService;

import java.util.concurrent.CopyOnWriteArraySet;

/**
 * Foreground service, который держит поверх всех приложений окно с точками.
 *
 * <p>Окно не перехватывает касания и не получает фокус. Два варианта окна:
 * <ul>
 *   <li>обычный оверлей ({@code TYPE_APPLICATION_OVERLAY}) — поверх приложений, но под
 *       шторкой; прозрачность не выше системного порога для «недоверенных» окон, иначе
 *       Android 12+ заблокирует касания приложений под ним;</li>
 *   <li>«Поверх шторки» ({@code TYPE_ACCESSIBILITY_OVERLAY}) — окно службы специальных
 *       возможностей: поверх шторки и системных окон, без потолка прозрачности.</li>
 * </ul>
 * Вариант переключается на лету, когда меняется настройка или включается/выключается служба.
 * На выключенном экране датчики не работают.
 */
public final class CueOverlayService extends Service {

    /** Слушатель включения и выключения эффекта; вызывается в главном потоке. */
    public interface StateListener {
        void onCuesStateChanged(boolean running);
    }

    private static final String ACTION_START = "com.motioncues.app.action.START";
    private static final String ACTION_STOP = "com.motioncues.app.action.STOP";
    private static final String EXTRA_FROM_NOTIFICATION = "from_notification";
    /** Пришёл через startForegroundService — на такой старт обязателен вызов startForeground. */
    private static final String EXTRA_START_CONTRACT = "start_contract";
    private static final String CHANNEL_ID = "cues";
    private static final int NOTIFICATION_ID = 1;
    /**
     * Тёплое окно после выключения: служба ещё работает, поэтому система не замораживает
     * процесс — повторное включение за это время мгновенно. Точки и уведомление
     * при этом гаснут сразу; окно и датчики тихо живут до конца окна.
     */
    private static final long STOP_DELAY_MS = 5000;

    private static final CopyOnWriteArraySet<StateListener> listeners = new CopyOnWriteArraySet<>();
    private static volatile boolean running;
    /** О чём пользователь просил в последний раз; может опережать реальное состояние. */
    private static volatile boolean desired;
    /** Открыт ли экран приложения — тогда точки скрыты. Только главный поток. */
    private static boolean appInForeground;
    private static CueOverlayService current;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable stopForReal = this::stopSelf;
    private WindowManager windowManager;
    private CueOverlayView overlayView;
    private MotionEngine engine;
    private AppSettings settings;
    private Notification notification;
    /** Вызван ли startForeground; сбрасывается только пересозданием службы. */
    private boolean foreground;
    private boolean receiverRegistered;

    private final SharedPreferences.OnSharedPreferenceChangeListener settingsListener = (prefs, key) -> {
        if (overlayView == null) {
            return;
        }
        if (AppSettings.KEY_ABOVE_SYSTEM.equals(key)) {
            refreshWindow();
        } else {
            // Цвет, размер, количество, режим, чувствительность, «Как на iPhone» — на лету
            overlayView.applySettings();
        }
    };

    private final BroadcastReceiver screenReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (overlayView == null) {
                return;
            }
            if (Intent.ACTION_SCREEN_OFF.equals(intent.getAction())) {
                overlayView.stop();
            } else if (Intent.ACTION_SCREEN_ON.equals(intent.getAction())) {
                overlayView.start();
            }
        }
    };

    public static void start(Context context) {
        desired = true;
        Intent intent = new Intent(context, CueOverlayService.class).setAction(ACTION_START);
        if (running) {
            // Служба уже работает — дешёвый рестарт: уведомление не перезапостится
            context.startService(intent);
        } else {
            context.startForegroundService(intent.putExtra(EXTRA_START_CONTRACT, true));
        }
    }

    public static void stop(Context context) {
        if (!desired) {
            return;
        }
        desired = false;
        context.startService(new Intent(context, CueOverlayService.class).setAction(ACTION_STOP));
    }

    /** Экраны приложения сообщают, открыты ли они: пока открыты, точки эффекта скрыты. */
    public static void setAppInForeground(boolean inForeground) {
        appInForeground = inForeground;
        if (current != null && current.overlayView != null) {
            current.overlayView.setHidden(inForeground);
        }
    }

    public static boolean isRunning() {
        return running;
    }

    /**
     * О чём пользователь просил в последний раз. Кнопке и плитке нужна именно она:
     * во время отложенной остановки эффект уже погашен, хотя служба ещё жива.
     */
    public static boolean isDesiredRunning() {
        return desired;
    }

    /** Можно ли показать точки: есть разрешение «Поверх других окон» или работает режим «Поверх шторки». */
    public static boolean canShowOverlay(Context context) {
        return Settings.canDrawOverlays(context) || useAccessibilityWindow(new AppSettings(context));
    }

    /**
     * Пересоздаёт окно с точками в нужном слое — когда меняется настройка «Поверх шторки»
     * или служба специальных возможностей включается/выключается. Только главный поток.
     */
    public static void refreshWindow() {
        CueOverlayService service = current;
        if (service == null || service.overlayView == null) {
            return;
        }
        service.handler.post(() -> {
            if (current != service || service.overlayView == null || !desired) {
                return;
            }
            service.hideOverlay();
            if (!service.showOverlay()) {
                service.stopSelf();
            }
        });
    }

    private static boolean useAccessibilityWindow(AppSettings settings) {
        return settings.aboveSystem() && CueAccessibilityService.current() != null;
    }

    public static void addStateListener(StateListener listener) {
        listeners.add(listener);
    }

    public static void removeStateListener(StateListener listener) {
        listeners.remove(listener);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : null;
        if (ACTION_STOP.equals(action)) {
            boolean wasDesired = desired;
            desired = false;
            // Выключение из уведомления — тот же отклик, что и с главного экрана
            if (wasDesired && intent.getBooleanExtra(EXTRA_FROM_NOTIFICATION, false)) {
                Haptics.get(this).play(HapticEffect.CUES_OFF);
            }
            if (overlayView == null) {
                stopSelf();
                return START_NOT_STICKY;
            }
            // Точки гаснут и уведомление уходит сразу, но окно и датчики живут
            // ещё немного — тёплое окно для повторного включения
            overlayView.setHidden(true);
            stopForeground(STOP_FOREGROUND_REMOVE);
            foreground = false;
            handler.removeCallbacks(stopForReal);
            handler.postDelayed(stopForReal, STOP_DELAY_MS);
            return START_NOT_STICKY;
        }

        desired = true;
        handler.removeCallbacks(stopForReal);
        // startForeground обязателен при контракте startForegroundService — иначе
        // система уронит приложение; при дешёвом рестарте он не нужен
        if (!foreground || intent.getBooleanExtra(EXTRA_START_CONTRACT, false)) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIFICATION_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else {
                startForeground(NOTIFICATION_ID, buildNotification());
            }
            foreground = true;
        }
        if (overlayView == null) {
            if (!showOverlay()) {
                stopSelf();
                return START_NOT_STICKY;
            }
        } else {
            // Включили снова, пока ждали остановку, — точки проявляются в том же окне
            overlayView.setHidden(appInForeground);
        }
        setRunning(true);
        return START_NOT_STICKY;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        current = this;
    }

    @Override
    public void onDestroy() {
        current = null;
        hideOverlay();
        desired = false;
        setRunning(false);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private boolean showOverlay() {
        settings = new AppSettings(this);
        if (!canShowOverlay(this)) {
            return false;
        }
        engine = new MotionEngine(this);
        if (!engine.isSupported()) {
            return false;
        }

        // Окно службы специальных возможностей — поверх шторки; иначе обычный оверлей
        boolean aboveSystem = useAccessibilityWindow(settings);
        Context owner = aboveSystem ? CueAccessibilityService.current() : this;
        int type = aboveSystem
                ? WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
                : WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY;

        // Оконный контекст получает смену ориентации и темы, как обычное окно
        Display display = getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY);
        Context windowContext = owner.createWindowContext(display, type, null);
        windowManager = windowContext.getSystemService(WindowManager.class);

        WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT);
        params.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        params.setFitInsetsTypes(0);
        // Без системной анимации появления окна — точки видны сразу, проявляет их сам View
        params.windowAnimations = 0;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            params.setCanPlayMoveAnimation(false);
        }
        // Окно службы — доверенное, потолка прозрачности нет: белые и чёрные точки — чистые
        params.alpha = aboveSystem ? 1f
                : windowContext.getSystemService(InputManager.class).getMaximumObscuringOpacityForTouch();
        params.setTitle(getString(R.string.app_name));

        overlayView = new CueOverlayView(windowContext, engine, params.alpha);
        overlayView.setHidden(appInForeground);
        windowManager.addView(overlayView, params);
        overlayView.start();
        settings.registerListener(settingsListener);

        IntentFilter filter = new IntentFilter(Intent.ACTION_SCREEN_OFF);
        filter.addAction(Intent.ACTION_SCREEN_ON);
        ContextCompat.registerReceiver(this, screenReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED);
        receiverRegistered = true;
        return true;
    }

    private void hideOverlay() {
        if (receiverRegistered) {
            unregisterReceiver(screenReceiver);
            receiverRegistered = false;
        }
        if (overlayView != null) {
            settings.unregisterListener(settingsListener);
            overlayView.stop();
            windowManager.removeViewImmediate(overlayView);
            overlayView = null;
        }
    }

    private Notification buildNotification() {
        if (notification != null) {
            return notification;
        }
        NotificationManager manager = getSystemService(NotificationManager.class);
        NotificationChannel channel = new NotificationChannel(CHANNEL_ID,
                getString(R.string.notification_channel), NotificationManager.IMPORTANCE_LOW);
        channel.setShowBadge(false);
        manager.createNotificationChannel(channel);

        PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getService(this, 1,
                new Intent(this, CueOverlayService.class).setAction(ACTION_STOP)
                        .putExtra(EXTRA_FROM_NOTIFICATION, true),
                PendingIntent.FLAG_IMMUTABLE);

        notification = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(getString(R.string.notification_title))
                .setContentText(getString(R.string.notification_text))
                .setContentIntent(open)
                .addAction(new Notification.Action.Builder(null, getString(R.string.action_turn_off), stop).build())
                .setCategory(Notification.CATEGORY_SERVICE)
                .setOngoing(true)
                .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
                .build();
        return notification;
    }

    private void setRunning(boolean value) {
        if (running == value) {
            return;
        }
        running = value;
        // Плитка в шторке показывает актуальное состояние, даже если её сейчас не видно
        CueTileService.refresh(this);
        for (StateListener listener : listeners) {
            listener.onCuesStateChanged(value);
        }
    }
}
