package org.mage.magezero;

import org.yaml.snakeyaml.Yaml;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Collections;
import java.util.Map;

public class Config {
    public static Config INSTANCE;

    public final String goesFirst;
    public String gameMode;
    public final PlayerConfig playerA;
    public final PlayerConfig playerB;
    public final TrainingConfig training;
    public final ServerConfig server;
    public final LoggingConfig logging;

    public static void load(String path) {
        try {
            Yaml yaml = new Yaml();
            Map<String, Object> raw = yaml.load(Files.newInputStream(Paths.get(path)));
            INSTANCE = new Config(raw);
        } catch (Exception e) {
            throw new RuntimeException("Failed to load config: " + path, e);
        }
    }

    public static void loadDefault() {
        try {
            Yaml yaml = new Yaml();
            File configFile = new File("config/config.yml");
            Map<String, Object> raw = yaml.load(Files.newInputStream(configFile.toPath()));
            INSTANCE = new Config(raw);
        } catch (Exception e) {
            throw new RuntimeException("Failed to load default config", e);
        }
    }

    @SuppressWarnings("unchecked")
    private Config(Map<String, Object> raw) {
        this.goesFirst = (String) raw.getOrDefault("goes_first", "random");
        this.gameMode= (String) raw.getOrDefault("game_mode", "normal");
        this.playerA = new PlayerConfig((Map<String, Object>) raw.get("player_a"));
        this.playerB = new PlayerConfig((Map<String, Object>) raw.get("player_b"));
        this.training = new TrainingConfig((Map<String, Object>) raw.get("training"));
        this.server = new ServerConfig((Map<String, Object>) raw.get("server"));
        this.logging = new LoggingConfig((Map<String, Object>) raw.get("logging"));
    }

    public static class PlayerConfig {
        public String deckPath;
        public String type;
        public String outputFile;
        public final PriorsConfig priors;
        public final NoiseConfig noise;
        public final SelectionConfig selection;
        public final MctsConfig mcts;
        public final GameplayConfig gameplay;
        public final HiddenInfoConfig hiddenInfo;

        @SuppressWarnings("unchecked")
        public PlayerConfig(Map<String, Object> raw) {
            this.deckPath = (String) raw.get("deckPath");
            this.type = (String) raw.getOrDefault("type", "mcts");
            this.outputFile = (String) raw.getOrDefault("output_file", "");
            this.priors = new PriorsConfig((Map<String, Object>) raw.getOrDefault("priors", Collections.emptyMap()));
            this.noise = new NoiseConfig((Map<String, Object>) raw.getOrDefault("noise", Collections.emptyMap()));
            this.selection = new SelectionConfig((Map<String, Object>) raw.getOrDefault("selection", Collections.emptyMap()));
            this.mcts = new MctsConfig((Map<String, Object>) raw.getOrDefault("mcts", Collections.emptyMap()));
            this.gameplay = new GameplayConfig((Map<String, Object>) raw.getOrDefault("gameplay", Collections.emptyMap()));
            this.hiddenInfo = new HiddenInfoConfig((Map<String, Object>) raw.getOrDefault("hiddenInfo", Collections.emptyMap()));
        }
    }

    public static class PriorsConfig {
        public final boolean priority;
        public final boolean target;
        public final boolean binary;
        public final boolean opponent;
        public final double priorTemperature;
        public final double priorBonus;

        public PriorsConfig(Map<String, Object> raw) {
            this.priority = (boolean) raw.getOrDefault("priority", false);
            this.target = (boolean) raw.getOrDefault("target", false);
            this.binary = (boolean) raw.getOrDefault("binary", false);
            this.opponent = (boolean) raw.getOrDefault("opponent", false);
            this.priorTemperature = ((Number) raw.getOrDefault("prior_temperature", 1.5)).doubleValue();
            this.priorBonus = ((Number) raw.getOrDefault("prior_bonus", 0.0)).doubleValue();

        }
    }

    /** Dirichlet noise on the root's priors, once per search; dirichlet_eps 0 = none. */
    public static class NoiseConfig {
        public final double dirichletEps;
        public final double dirichletAlpha;

        public NoiseConfig(Map<String, Object> raw) {
            for (String old : new String[]{"enabled", "dirichlet_noise", "selection_temperature"}) {
                if (raw.containsKey(old)) {  // the keys before dirichlet_eps / dirichlet_alpha and selection:
                    throw new IllegalArgumentException("noise." + old + " is no longer read: use noise.dirichlet_eps / noise.dirichlet_alpha and selection.sample / selection.temperature");
                }
            }
            this.dirichletEps = ((Number) raw.getOrDefault("dirichlet_eps", 0.0)).doubleValue();
            this.dirichletAlpha = ((Number) raw.getOrDefault("dirichlet_alpha", 0.3)).doubleValue();
        }
    }

    /** Move choice: the most-visited move, or (sample) one sampled with probability proportional to visits^(1/temperature). */
    public static class SelectionConfig {
        public final boolean sample;
        public final double temperature;

        public SelectionConfig(Map<String, Object> raw) {
            this.sample = (boolean) raw.getOrDefault("sample", false);
            this.temperature = ((Number) raw.getOrDefault("temperature", 1.0)).doubleValue();
        }
    }

    public static class MctsConfig {
        public final int searchBudget;
        public final int timeoutMs;
        public final int maxPending;
        public final double tdDiscount;
        public final double backpropDiscount;
        public final double c_puct;
        public boolean offlineMode;
        public boolean pruneDuplicateStates;
        public boolean pimc;


        public MctsConfig(Map<String, Object> raw) {
            this.searchBudget = ((Number) raw.getOrDefault("search_budget", 300)).intValue();
            this.timeoutMs = ((Number) raw.getOrDefault("timeout_ms", 4000)).intValue();
            this.maxPending = ((Number) raw.getOrDefault("max_pending", 4)).intValue();
            this.tdDiscount = ((Number) raw.getOrDefault("td_discount", 0.95)).doubleValue();
            this.backpropDiscount = ((Number) raw.getOrDefault("backprop_discount", 0.99)).doubleValue();
            this.c_puct = ((Number) raw.getOrDefault("c_puct", 1.0)).doubleValue();
            this.offlineMode = (boolean) raw.getOrDefault("offline_mode", false);
            this.pruneDuplicateStates = (boolean) raw.getOrDefault("prune_duplicate_states", false);
            this.pimc = (boolean) raw.getOrDefault("pimc", false);
        }
    }

    public static class GameplayConfig {
        public final boolean mulligans;
        public boolean manualTap;

        public GameplayConfig(Map<String, Object> raw) {
            this.mulligans = (boolean) raw.getOrDefault("mulligans_enabled", true);
            this.manualTap = (boolean) raw.getOrDefault("manual_tapping", false);
        }
    }
    public static class HiddenInfoConfig {
        public final boolean opponentHand;

        public HiddenInfoConfig(Map<String, Object> raw) {
            this.opponentHand = (boolean) raw.getOrDefault("see_opponent_hand", true);
        }
    }

    public static class TrainingConfig {
        public int games;
        public final int gamesPerFile;
        public int maxTurns;
        public int maxMinutes;
        public int threads;
        public final boolean trainOpponentHead;

        public TrainingConfig(Map<String, Object> raw) {
            this.games = ((Number) raw.getOrDefault("games", 1000)).intValue();
            this.gamesPerFile = ((Number) raw.getOrDefault("games_per_file", 200)).intValue();
            this.maxTurns = ((Number) raw.getOrDefault("max_turns", 50)).intValue();
            this.maxMinutes = ((Number) raw.getOrDefault("max_minutes", 20)).intValue();
            this.threads = ((Number) raw.getOrDefault("threads", 2)).intValue();
            this.trainOpponentHead = (boolean) raw.getOrDefault("train_opponent_head", false);
        }
    }

    public static class ServerConfig {
        public final String host;
        public final int port;
        public final int opponentPort;
        public final int max_requests;
        public final int max_batch;
        public final int batch_timeout_us;

        public ServerConfig(Map<String, Object> raw) {
            this.host = (String) raw.getOrDefault("host", "localhost");
            this.port = ((Number) raw.getOrDefault("port", 8080)).intValue();
            this.opponentPort = ((Number) raw.getOrDefault("opponent_port", 8081)).intValue();
            this.max_requests = ((Number) raw.getOrDefault("max_requests", 8)).intValue();
            this.max_batch = ((Number) raw.getOrDefault("max_batch", 32)).intValue();
            this.batch_timeout_us = ((Number) raw.getOrDefault("batch_timeout_us", 32000)).intValue();
        }
    }

    public static class LoggingConfig {
        public final boolean logFeatureHash;
        public final boolean writeFinalWR;
        public final boolean showWr;

        public LoggingConfig(Map<String, Object> raw) {
            this.logFeatureHash = (boolean) raw.getOrDefault("log_feature_hash", false);
            this.writeFinalWR = (boolean) raw.getOrDefault("save_final_wr", true);
            this.showWr = (boolean) raw.getOrDefault("show_wr", true);
        }
    }
}