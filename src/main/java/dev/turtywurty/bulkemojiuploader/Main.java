package dev.turtywurty.bulkemojiuploader;

import ch.qos.logback.classic.Logger;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import kotlin.Pair;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.JDABuilder;
import net.dv8tion.jda.api.entities.Icon;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Locale;
import java.util.Queue;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

public class Main {
    private static final String DEV_TOKEN = "";
    private static final String PROD_TOKEN = "";
    private static final int RATELIMIT = 5;
    private static final Path EMOJIS_PATH = Path.of("emojis");
    private static final Path EMOJIS_JSON_PATH = Path.of("emojis.json");
    private static final boolean STOP_ON_ERROR = true;
    private static final long MAX_SIZE = 33554432;
    private static final boolean PERFORM_RESIZE = true;

    private static final Logger LOGGER = (Logger) LoggerFactory.getLogger("BulkEmojiUploader");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    public static void main(String[] args) throws InterruptedException {
        JDA devJda = JDABuilder.createLight(DEV_TOKEN).build().awaitReady();
        LOGGER.info("Dev JDA built");

        JDA prodJda = JDABuilder.createLight(PROD_TOKEN).build().awaitReady();
        LOGGER.info("Prod JDA built");

        Queue<Pair<String, Path>> emojiPaths = new ArrayDeque<>();
        try (Stream<Path> iconsStream = Files.list(EMOJIS_PATH)) {
            for (Path iconPath : iconsStream.toList()) {
                if (Files.isDirectory(iconPath))
                    continue;

                String fileName = iconPath.getFileName().toString();
                if (!fileName.endsWith(".png"))
                    continue;

                String operatorName = fileName.substring(0, fileName.length() - ".png".length()).toLowerCase(Locale.ROOT);
                if (Files.size(iconPath) > MAX_SIZE) {
                    if (PERFORM_RESIZE) {
                        Path resizedPath = EMOJIS_PATH.resolve("resized");
                        if (Files.notExists(resizedPath)) {
                            Files.createDirectories(resizedPath);
                        }

                        Path newPath = resizedPath.resolve(fileName);
                        try {
                            ImageResizer.resizeImage(iconPath, newPath, MAX_SIZE);
                        } catch (Exception exception) {
                            LOGGER.error("Failed to resize image for operator: {}", operatorName.toLowerCase(Locale.ROOT), exception);
                            if (STOP_ON_ERROR) {
                                System.exit(1);
                            }
                            continue;
                        }

                        iconPath = newPath;
                        LOGGER.info("Resized image for operator: {}", operatorName.toLowerCase(Locale.ROOT));
                    } else {
                        LOGGER.warn("Operator image too large, skipping: {}", fileName);
                        if (STOP_ON_ERROR) {
                            System.exit(1);
                        }

                        continue;
                    }
                }

                emojiPaths.add(new Pair<>(operatorName, iconPath));
                LOGGER.info("Queued operator: {}", operatorName);
            }
        } catch (Exception exception) {
            throw new RuntimeException("Failed to list emoji paths", exception);
        }

        JsonObject emojisJson;
        try {
            String emojisJsonString = Files.readString(EMOJIS_JSON_PATH);
            emojisJson = GSON.fromJson(emojisJsonString, JsonObject.class);
        } catch (Exception exception) {
            throw new RuntimeException("Failed to read emojis.json", exception);
        }

        JsonObject devObject = emojisJson.getAsJsonObject("dev");
        JsonObject prodObject = emojisJson.getAsJsonObject("prod");
        LOGGER.info("Loaded emojis.json");

        handleExistingEmojis(devJda, devObject, emojiPaths, true);
        handleExistingEmojis(prodJda, prodObject, emojiPaths, false);

        ScheduledExecutorService executorService = Executors.newScheduledThreadPool(1);
        LOGGER.info("Starting scheduled emoji uploader");
        executorService.scheduleAtFixedRate(
                () -> {
                    try {
                        runExecution(devJda, prodJda, emojiPaths, emojisJson, devObject, prodObject, executorService);
                    } catch (InterruptedException exception) {
                        Thread.currentThread().interrupt();
                        LOGGER.error("Emoji upload execution interrupted", exception);
                    }
                },
                10,
                RATELIMIT,
                TimeUnit.SECONDS);
    }

    private static void handleExistingEmojis(JDA jda, JsonObject jsonObject, Queue<Pair<String, Path>> emojiPaths, boolean isDev) {
        Queue<Pair<String, Path>> pathsCopy = new ArrayDeque<>(emojiPaths);
        jda.retrieveApplicationEmojis().queue(existingEmojis -> {
            for (var emoji : existingEmojis) {
                String name = emoji.getName().toLowerCase(Locale.ROOT);
                if (pathsCopy.stream().anyMatch(pair -> pair.getFirst().equals(name))) {
                    LOGGER.info("Emoji already exists for operator: {} in {} environment, skipping upload", name, isDev ? "dev" : "production");
                    emojiPaths.removeIf(pair -> pair.getFirst().equals(name));
                    jsonObject.addProperty(name, emoji.getIdLong());
                }
            }
        }, throwable -> {
            LOGGER.error("Failed to retrieve existing emojis in {} environment", isDev ? "dev" : "production", throwable);
            if (STOP_ON_ERROR) {
                System.exit(1);
            }
        });
    }

    private static void runExecution(JDA devJda, JDA prodJda, Queue<Pair<String, Path>> emojiPaths, JsonObject emojisJson, JsonObject devObject, JsonObject prodObject, ScheduledExecutorService executorService) throws InterruptedException {
        LOGGER.info("Starting emoji upload execution. {} emojis remaining", emojiPaths.size());

        if (emojiPaths.isEmpty()) {
            emojisJson.add("dev", devObject);
            emojisJson.add("prod", prodObject);
            try {
                Files.writeString(EMOJIS_JSON_PATH, GSON.toJson(emojisJson));
            } catch (IOException exception) {
                throw new RuntimeException("Failed to write emojis.json", exception);
            }

            LOGGER.info("All emojis processed, shutting down");
            if (!executorService.awaitTermination(5, TimeUnit.SECONDS)) {
                executorService.shutdownNow();
            }

            return;
        }

        Pair<String, Path> pair = emojiPaths.poll();
        if (pair == null)
            return;

        String name = pair.getFirst();
        Path path = pair.getSecond();

        byte[] fileBytes;
        try {
            fileBytes = Files.readAllBytes(path);
        } catch (IOException exception) {
            LOGGER.error("Failed to read file for operator: {}", name, exception);
            if (STOP_ON_ERROR) {
                System.exit(1);
            }

            return;
        }

        var icon = Icon.from(fileBytes, Icon.IconType.PNG);
        createEmoji(devJda, name, icon, devObject, true);
        createEmoji(prodJda, name, icon, prodObject, false);
    }

    private static void createEmoji(JDA jda, String name, Icon icon, JsonObject jsonObject, boolean isDev) {
        jda.createApplicationEmoji(name, icon).queue(emoji -> {
            jsonObject.addProperty(name, emoji.getIdLong());
            LOGGER.info("Created emoji for operator: {} in {} environment", name, isDev ? "dev" : "production");
        }, throwable -> {
            LOGGER.error("Failed to create emoji for operator: {} in {} environment", name, isDev ? "dev" : "production", throwable);
            if (STOP_ON_ERROR) {
                System.exit(1);
            }
        });
    }
}
