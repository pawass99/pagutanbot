package com.ibot.coordinator;

import com.ibot.common.Common.DownloadJob;
import com.ibot.common.Common.DownloadResultHeader;
import com.ibot.common.Common.UrlValidator;
import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Locale;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.telegram.telegrambots.client.okhttp.OkHttpTelegramClient;
import org.telegram.telegrambots.longpolling.util.LongPollingSingleThreadUpdateConsumer;
import org.telegram.telegrambots.meta.api.methods.send.SendDocument;
import org.telegram.telegrambots.meta.api.methods.send.SendMessage;
import org.telegram.telegrambots.meta.api.methods.send.SendVideo;
import org.telegram.telegrambots.meta.api.objects.InputFile;
import org.telegram.telegrambots.meta.api.objects.Update;
import org.telegram.telegrambots.meta.exceptions.TelegramApiException;
import org.telegram.telegrambots.meta.generics.TelegramClient;

public final class TelegramBot implements LongPollingSingleThreadUpdateConsumer, WorkerSession.ResultListener {
    private static final Logger LOGGER = LoggerFactory.getLogger(TelegramBot.class);
    private static final String BOT_USERNAME = "TelegramBot";
    private static final String START_TEXT = "Halo! Kirim tautan video di chat pribadi. Di grup, gunakan "
            + "/download@TelegramBot <tautan>. Batas hasil 48 MB.";
    private static final String HELP_TEXT = "Chat pribadi: kirim URL HTTP(S) langsung atau /download <tautan>.\n"
            + "Grup: /download@TelegramBot <tautan>.\n"
            + "Sumber yang didukung mengikuti kemampuan yt-dlp; batas ukuran hasil 48 MB.";
    private final TelegramClient telegramClient;
    private final DownloadDispatcher dispatcher;

    public TelegramBot(String token, DownloadDispatcher dispatcher) {
        telegramClient = new OkHttpTelegramClient(token);
        this.dispatcher = dispatcher;
    }

    @Override
    public void consume(Update update) {
        if (update == null || !update.hasMessage() || !update.getMessage().hasText()) {
            return;
        }
        var message = update.getMessage();
        String chatType = message.getChat().getType();
        boolean privateChat = "private".equals(chatType);
        boolean groupChat = "group".equals(chatType) || "supergroup".equals(chatType);
        if (!privateChat && !groupChat) {
            return;
        }
        String text = message.getText().trim();
        String command = commandName(text, privateChat);
        if ("/start".equals(command)) {
            reply(message.getChatId(), START_TEXT);
            return;
        }
        if ("/help".equals(command)) {
            reply(message.getChatId(), HELP_TEXT);
            return;
        }

        DownloadRequestParser.ParseResult result = DownloadRequestParser.parse(text, privateChat);
        if (result.ignored()) {
            return;
        }
        if (!result.accepted()) {
            reply(message.getChatId(), result.error());
            return;
        }
        DownloadJob job = new DownloadJob(UUID.randomUUID().toString(), message.getChatId(), result.url());
        if (!dispatcher.submit(job)) {
            reply(message.getChatId(), "Antrean sedang penuh. Coba lagi sebentar.");
            return;
        }
        reply(message.getChatId(), "Tautan diterima. Unduhan sedang diproses.");
    }

    private static String commandName(String text, boolean privateChat) {
        String token = text.split("\\s+", 2)[0];
        int at = token.indexOf('@');
        if (at >= 0) {
            if (!token.substring(at + 1).equalsIgnoreCase(BOT_USERNAME)) {
                return "";
            }
            token = token.substring(0, at);
        } else if (!privateChat) {
            return "";
        }
        return token.toLowerCase(Locale.ROOT);
    }

    private void reply(long chatId, String text) {
        try {
            telegramClient.execute(SendMessage.builder().chatId(chatId).text(text).build());
        } catch (TelegramApiException e) {
            LOGGER.warn("Unable to send bot message: {}", e.getClass().getSimpleName());
        }
    }

    @Override
    public void completed(DownloadJob job, Path file, DownloadResultHeader header) throws TelegramApiException {
        File upload = file.toFile();
        if (header.fileName().toLowerCase(Locale.ROOT).endsWith(".mp4")) {
            telegramClient.execute(SendVideo.builder()
                    .chatId(job.chatId())
                    .video(new InputFile(upload))
                    .caption(header.caption())
                    .build());
        } else {
            telegramClient.execute(SendDocument.builder()
                    .chatId(job.chatId())
                    .document(new InputFile(upload))
                    .caption(header.caption())
                    .build());
        }
        LOGGER.info("Telegram accepted upload for job {}", job.id());
    }

    @Override
    public void failed(DownloadJob job, String reason) {
        reply(job.chatId(), "Unduhan gagal. Periksa tautan dan coba lagi.");
    }
}

final class DownloadRequestParser {
    private static final String GROUP_COMMAND = "/download@pagutanbot";

    private DownloadRequestParser() {
    }

    public static ParseResult parse(String text, boolean privateChat) {
        if (text == null || text.isBlank()) {
            return ParseResult.notRecognized();
        }
        String value = text.trim();
        String url;
        if (privateChat && startsWithHttpScheme(value)) {
            url = value;
        } else {
            String[] parts = value.split("\\s+", 2);
            String command = parts[0].toLowerCase(Locale.ROOT);
            boolean recognized = privateChat
                    ? command.equals("/download") || command.equals(GROUP_COMMAND)
                    : command.equals(GROUP_COMMAND);
            if (!recognized) {
                return ParseResult.notRecognized();
            }
            if (parts.length != 2 || parts[1].isBlank() || parts[1].trim().contains(" ")) {
                return ParseResult.invalid("Kirim satu tautan setelah perintah /download.");
            }
            url = parts[1].trim();
        }
        try {
            return ParseResult.accepted(UrlValidator.parseHttpUrl(url).toString());
        } catch (IOException e) {
            return ParseResult.invalid("Tautan harus berupa URL HTTP atau HTTPS yang valid.");
        }
    }

    private static boolean startsWithHttpScheme(String value) {
        String lower = value.toLowerCase(Locale.ROOT);
        return lower.startsWith("http://") || lower.startsWith("https://");
    }

    public record ParseResult(boolean recognized, String url, String error) {
        public boolean accepted() {
            return url != null;
        }

        public boolean ignored() {
            return !recognized;
        }

        private static ParseResult notRecognized() {
            return new ParseResult(false, null, null);
        }

        private static ParseResult invalid(String error) {
            return new ParseResult(true, null, error);
        }

        private static ParseResult accepted(String url) {
            return new ParseResult(true, url, null);
        }
    }
}
