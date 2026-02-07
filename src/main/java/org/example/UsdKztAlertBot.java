package org.example;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.telegram.telegrambots.bots.TelegramLongPollingBot;
import org.telegram.telegrambots.meta.api.methods.send.SendMessage;
import org.telegram.telegrambots.meta.api.objects.Update;
import org.telegram.telegrambots.meta.exceptions.TelegramApiException;

import java.io.*;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * created by https://t.me/BotFather
 *
 * bot name: exchange_alerts
 * username: krev_exchange_alerts_bot => t.me/krev_exchange_alerts_bot
 *
 * For a description of the Bot API, see this page: https://core.telegram.org/bots/api
 */
public class UsdKztAlertBot extends TelegramLongPollingBot {

    private static final String BOT_TOKEN = System.getenv("TELEGRAM_BOT_TOKEN");
    private static final String BOT_USERNAME = System.getenv("TELEGRAM_BOT_USERNAME");
    private static final double THRESHOLD = 500.0; // порог срабатывания

    private final Set<Long> subscribers = new HashSet<>();
    private final File subscribersFile = new File("subscribers.txt");
    private final OkHttpClient httpClient = new OkHttpClient();
    private final Gson gson = new Gson();
    private Double lastRate = null;

    public UsdKztAlertBot() {
        loadSubscribers();
        startRateChecker();
    }

    @Override
    public void onUpdateReceived(Update update) {
        if (update.hasMessage() && update.getMessage().hasText()) {
            long chatId = update.getMessage().getChatId();
            String text = update.getMessage().getText();

            switch (text) {
                case "/start":
                    handleStart(chatId);
                    break;
                case "/subscribe":
                    handleSubscribe(chatId);
                    break;
                case "/unsubscribe":
                    handleUnsubscribe(chatId);
                    break;
                case "/rate":
                    sendCurrentRate(chatId);
                    break;
                case "/help":
                    sendHelp(chatId);
                    break;
                default:
                    sendUnknownCommand(chatId);
            }
        }
    }

    private void handleStart(long chatId) {
        String message = """
                💵 USD/KZT Alert Bot
                                
                Этот бот уведомляет вас, когда курс доллара к тенге падает ниже 500₸.
                                
                Доступные команды:
                /subscribe — подписаться на уведомления
                /unsubscribe — отписаться
                /rate — текущий курс
                /help — справка
                                
                ⚠️ По умолчанию вы автоматически подписаны после /start
                """;

        sendMsg(chatId, message);
        subscribe(chatId);
    }

    private void handleSubscribe(long chatId) {
        if (subscribers.add(chatId)) {
            saveSubscribers();
            sendMsg(chatId, "✅ Вы подписаны на уведомления о курсе USD/KZT!");
        } else {
            sendMsg(chatId, "ℹ️ Вы уже подписаны на уведомления.");
        }
    }

    private void handleUnsubscribe(long chatId) {
        if (subscribers.remove(chatId)) {
            saveSubscribers();
            sendMsg(chatId, "❌ Вы отписались от уведомлений.");
        } else {
            sendMsg(chatId, "ℹ️ Вы не были подписаны.");
        }
    }

    private void sendCurrentRate(long chatId) {
        try {
            double rate = fetchUsdKztRate();
            String status = rate < THRESHOLD ? " 🚨 НИЖЕ 500!" : "";
            sendMsg(chatId, String.format(
                    "📊 Текущий курс:\n1 USD = %.2f KZT%s\n\nПоследняя проверка: %s",
                    rate, status, LocalDateTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss dd.MM.yyyy"))
            ));
        } catch (Exception e) {
            sendMsg(chatId, "❌ Ошибка получения курса: " + e.getMessage());
        }
    }

    private void sendHelp(long chatId) {
        sendMsg(chatId, """
                📌 Как это работает:
                                
                1. Бот проверяет курс каждые 10 минут
                2. При падении ниже 500₸ — отправляет уведомление всем подписчикам
                3. Уведомление приходит только при изменении состояния (чтобы не спамить)
                                
                💡 Совет: курс обычно колеблется в районе 450-480₸, поэтому порог 500₸ сработает при сильном падении.
                """);
    }

    private void sendUnknownCommand(long chatId) {
        sendMsg(chatId, "❓ Неизвестная команда. Используйте /help для справки.");
    }

    /**
     * Получает актуальный курс USD/KZT с автоматическим fallback
     * @return курс продажи доллара (sell rate)
     * @throws IOException при ошибке всех источников
     */
    public double fetchUsdKztRate() throws IOException {
        // Источник 1: kursy.kz (лучший для Казахстана)
        try {
            double rate = fetchFromKursyKz();
            if (rate > 0) {
                System.out.println("[kursy.kz] Успешно получен курс: " + rate);
                return rate;
            }
        } catch (Exception e) {
            System.err.println("[kursy.kz] Ошибка: " + e.getMessage());
        }

        throw new IOException("Все источники курса недоступны");
    }

    private double fetchFromKursyKz() throws IOException {
        Request request = new Request.Builder()
                .url("https://kursy.kz/api/v1/rate/")
                .header("User-Agent", "USD/KZT Bot (+https://github.com/yourname/bot)")
                .build();

        try (Response response = httpClient.newCall(request).execute()) {
            if (!response.isSuccessful()) {
                throw new IOException("HTTP " + response.code());
            }

            String json = response.body().string();
            JsonObject root = gson.fromJson(json, JsonObject.class);

            if (root.has("rates") && root.getAsJsonObject("rates").has("USD")) {
                JsonObject usd = root.getAsJsonObject("rates").getAsJsonObject("USD");
                // Берём курс продажи (рыночный)
                if (usd.has("sell")) {
                    return usd.get("sell").getAsDouble();
                }
                // Если нет sell — берём официальный НБ
                if (usd.has("nb")) {
                    return usd.get("nb").getAsDouble();
                }
            }
            throw new IOException("Некорректный формат ответа kursy.kz");
        }
    }

    // Получение курса из бесплатного API
//    private double fetchUsdKztRate() throws IOException {
//        return 505.0;
        // Бесплатный источник без API-ключа (обновляется ежедневно)
//        Request request = new Request.Builder()
//                .url("https://cdn.jsdelivr.net/gh/fawazahmed0/currency-api@1/latest/currencies/usd/kzt.min.json")
//                .header("User-Agent", "USD/KZT Bot")
//                .build();
//
//        try (Response response = httpClient.newCall(request).execute()) {
//            if (!response.isSuccessful()) {
//                throw new IOException("HTTP error: " + response.code());
//            }
//
//            String json = Objects.requireNonNull(response.body()).string();
//            JsonObject obj = gson.fromJson(json, JsonObject.class);
//            return obj.get("kzt").getAsDouble();
//        }
//    }

    // Проверка курса и отправка уведомлений
    private void checkRateAndNotify() {
        try {
            double currentRate = fetchUsdKztRate();
            System.out.println("[" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss")) +
                    "] Текущий курс: 1 USD = " + String.format("%.2f", currentRate) + " KZT");

            // Уведомление только при переходе через порог
            if (currentRate < THRESHOLD && (lastRate == null || lastRate >= THRESHOLD)) {
                String alertMessage = String.format(
                        "🚨 ВНИМАНИЕ! Курс упал ниже %s₸!\n\n" +
                                "💵 Текущий курс: 1 USD = %.2f KZT\n\n" +
                                "Время: %s",
                        THRESHOLD,
                        currentRate,
                        LocalDateTime.now().format(DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm"))
                );

                notifyAllSubscribers(alertMessage);
                System.out.println(">>> Отправлено уведомление " + subscribers.size() + " подписчикам!");
            }

            lastRate = currentRate;
        } catch (Exception e) {
            System.err.println("Ошибка проверки курса: " + e.getMessage());
        }
    }

    private void notifyAllSubscribers(String message) {
        subscribers.forEach(chatId -> {
            try {
                sendMsg(chatId, message);
                Thread.sleep(100); // избегаем лимитов Telegram API
            } catch (Exception e) {
                System.err.println("Ошибка отправки в чат " + chatId + ": " + e.getMessage());
                if (e.getMessage().contains("chat not found")) {
                    subscribers.remove(chatId); // удаляем несуществующие чаты
                    saveSubscribers();
                }
            }
        });
    }

    private void sendMsg(long chatId, String text) {
        SendMessage msg = new SendMessage();
        msg.setChatId(String.valueOf(chatId));
        msg.setText(text);
        try {
            execute(msg);
        } catch (TelegramApiException e) {
            System.err.println("Telegram API ошибка: " + e.getMessage());
        }
    }

    // Управление подписчиками
    private void subscribe(long chatId) {
        subscribers.add(chatId);
        saveSubscribers();
    }

    private void loadSubscribers() {
        if (subscribersFile.exists()) {
            try (BufferedReader reader = new BufferedReader(new FileReader(subscribersFile))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    subscribers.add(Long.parseLong(line.trim()));
                }
                System.out.println("Загружено " + subscribers.size() + " подписчиков из файла");
            } catch (Exception e) {
                System.err.println("Ошибка загрузки подписчиков: " + e.getMessage());
            }
        }
    }

    private void saveSubscribers() {
        try (BufferedWriter writer = new BufferedWriter(new FileWriter(subscribersFile))) {
            for (Long chatId : subscribers) {
                writer.write(String.valueOf(chatId));
                writer.newLine();
            }
            System.out.println("Сохранено " + subscribers.size() + " подписчиков в файл");
        } catch (Exception e) {
            System.err.println("Ошибка сохранения подписчиков: " + e.getMessage());
        }
    }

    // Запуск периодической проверки
    private void startRateChecker() {
        ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(1);

        // Первый запуск сразу + затем каждые 10 минут
        scheduler.scheduleAtFixedRate(
                this::checkRateAndNotify,
                0,
                10,
                TimeUnit.MINUTES
        );

        System.out.println("✅ Планировщик запущен: проверка курса каждые 10 минут");
    }

    @Override
    public String getBotUsername() {
        return BOT_USERNAME;
    }

    @Override
    public String getBotToken() {
        return BOT_TOKEN;
    }

    // Запуск бота
    public static void main(String[] args) {
        if (BOT_TOKEN == null || BOT_TOKEN.isEmpty()) {
            System.err.println("❌ ОШИБКА: Переменная окружения TELEGRAM_BOT_TOKEN не установлена!");
            System.out.println("\nКак установить:");
            System.out.println("Windows PowerShell: $env:TELEGRAM_BOT_TOKEN='ваш_токен'");
            System.out.println("Linux/macOS: export TELEGRAM_BOT_TOKEN='ваш_токен'");
            System.exit(1);
        }

        if (BOT_USERNAME == null || BOT_USERNAME.isEmpty()) {
            System.err.println("❌ ОШИБКА: Переменная окружения TELEGRAM_BOT_USERNAME не установлена!");
            System.exit(1);
        }

        try {
            var bot = new UsdKztAlertBot();
            var botsApi = new org.telegram.telegrambots.meta.TelegramBotsApi(
                    org.telegram.telegrambots.updatesreceivers.DefaultBotSession.class
            );
            botsApi.registerBot(bot);

            System.out.println("✅ Бот @" + BOT_USERNAME + " запущен!");
            System.out.println("💡 Напишите ему в Telegram: https://t.me/" + BOT_USERNAME);
        } catch (Exception e) {
            System.err.println("❌ Ошибка запуска бота: " + e.getMessage());
            e.printStackTrace();
        }
    }
}
