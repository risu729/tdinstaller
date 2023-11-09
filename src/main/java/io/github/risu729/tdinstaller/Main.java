package io.github.risu729.tdinstaller;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkState;

import com.google.common.collect.MoreCollectors;
import com.google.common.io.MoreFiles;
import com.google.common.io.RecursiveDeleteOption;
import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import lombok.experimental.UtilityClass;
import net.lingala.zip4j.ZipFile;
import net.lingala.zip4j.model.FileHeader;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import org.jetbrains.annotations.NotNull;
import org.jsoup.Jsoup;

@UtilityClass
public class Main {

  private final OkHttpClient CLIENT = new OkHttpClient();
  private final Gson GSON = new Gson();

  public void main(@NotNull String @NotNull [] args) throws IOException {

    // this is a windows only application
    checkState(System.getProperty("os.name").toLowerCase().startsWith("win"), "Windows only");

    System.out.println(
        """
         _      _ _           _        _ _
        | |_ __| (_)_ __  ___| |_ __ _| | | ___ _ __
        | __/ _` | | '_ \\/ __| __/ _` | | |/ _ \\ '__|
        | || (_| | | | | \\__ \\ || (_| | | |  __/ |
         \\__\\__,_|_|_| |_|___/\\__\\__,_|_|_|\\___|_|
        """);

    HttpUrl prevBdsUrl = null;
    HttpUrl prevLiteLoaderUrl = null;
    HttpUrl prevTrapdoorUrl = null;
    if (!(args.length == 0)) {
      checkArgument(args.length == 3);
      var prevUrls = Arrays.stream(args).map(HttpUrl::parse).toList();
      prevBdsUrl = prevUrls.get(0);
      prevLiteLoaderUrl = prevUrls.get(1);
      prevTrapdoorUrl = prevUrls.get(2);
    }

    System.out.println("Searching for latest versions...");
    var bdsUrl = getLatestBdsUrl();
    System.out.println("Bedrock Dedicated Server: " + bdsUrl);
    var liteLoaderUrl = getLatestAssetUrl("LiteLDev", "LiteLoaderBDS", "LiteLoaderBDS.zip"::equals);
    System.out.println("LiteLoaderBDS: " + liteLoaderUrl);
    var trapdoorUrl =
        getLatestAssetUrl(
            "bedrock-dev",
            "trapdoor-ll",
            Pattern.compile("trapdoor-[0-9a-z-.]+\\.zip").asMatchPredicate());
    System.out.println("Trapdoor: " + trapdoorUrl);

    if (bdsUrl.equals(prevBdsUrl)
        && liteLoaderUrl.equals(prevLiteLoaderUrl)
        && trapdoorUrl.equals(prevTrapdoorUrl)) {
      System.out.println("No updates available.");
      return;
    }

    System.out.println("Downloading files...");
    var tempDir = Files.createTempDirectory("tdinstaller");
    Runtime.getRuntime()
        .addShutdownHook(
            new Thread(
                () -> {
                  try {
                    MoreFiles.deleteRecursively(tempDir, RecursiveDeleteOption.ALLOW_INSECURE);
                  } catch (IOException e) {
                    throw new UncheckedIOException(e);
                  }
                }));

    var bds = download(bdsUrl, tempDir.resolve("bds.zip"));
    var liteLoader = download(liteLoaderUrl, tempDir.resolve("liteLoader.zip"));
    var trapdoor = download(trapdoorUrl, tempDir.resolve("trapdoor.zip"));
    System.out.println("Download completed.");

    System.out.println("Unzipping...");
    var server = tempDir.resolve("server");
    unzip(bds, server, List.of(), UnaryOperator.identity());
    unzip(liteLoader, server, List.of("LLMoney.dll"), UnaryOperator.identity());
    unzip(
        trapdoor,
        server,
        List.of("installer.exe", "metadata"),
        // add prefix to files in root, e.g: /README.md -> /trapdoor_README.md
        path ->
            path.getNameCount() == 2
                ? path.resolveSibling("trapdoor_" + path.getFileName().toString())
                : path);
    System.out.println("Unzip completed.");

    System.out.println("Running LLPeEditor...");
    runExe("LLPeEditor.exe", server, line -> line.contains("Created"));

    System.out.println("Zipping server...");
    var out = Path.of("out");
    Files.createDirectories(out);

    zip(out.resolve("trapdoor-server.zip"), server, List.of());
    // omit some files to avoid overwriting
    zip(
        out.resolve("trapdoor-server-for-update.zip"),
        server,
        List.of("server.properties", "allowlist.json", "permissions.json"));

    System.out.printf("Finished installing Trapdoor. The server is in %s directory.%n", out);
  }

  private @NotNull HttpUrl getLatestBdsUrl() throws IOException {
    return Jsoup.connect("https://www.minecraft.net/en-us/download/server/bedrock")
        .get()
        .body()
        .select("a[href]")
        .stream()
        .map(element -> element.attr("href"))
        .filter(
            Pattern.compile(
                    "https://minecraft\\.azureedge\\.net/bin-win/bedrock-server-(?:\\d+\\.)+zip")
                .asMatchPredicate())
        .collect(Collectors.collectingAndThen(MoreCollectors.onlyElement(), HttpUrl::parse));
  }

  @SuppressWarnings({"EmptyClass", "unchecked"})
  private @NotNull HttpUrl getLatestAssetUrl(
      @NotNull String owner,
      @NotNull String repo,
      @NotNull Predicate<? super String> assetNameFilter)
      throws IOException {
    List<Map<String, Object>> releases;
    try (var response =
        CLIENT
            .newCall(
                new Request.Builder()
                    // do not use /latest to include pre-releases
                    .url("https://api.github.com/repos/%s/%s/releases".formatted(owner, repo))
                    .build())
            .execute()) {
      releases = GSON.fromJson(response.body().string(), new TypeToken<>() {});
    }
    return ((Collection<Map<String, Object>>) releases.get(0).get("assets"))
        .stream()
            .filter(asset -> assetNameFilter.test((String) asset.get("name")))
            .collect(
                Collectors.collectingAndThen(
                    MoreCollectors.onlyElement(),
                    asset -> HttpUrl.parse((String) asset.get("browser_download_url"))));
  }

  private @NotNull Path download(@NotNull HttpUrl url, @NotNull Path dest) throws IOException {
    try (var response = CLIENT.newCall(new Request.Builder().url(url).build()).execute()) {
      Files.copy(response.body().byteStream(), dest);
    }
    return dest;
  }

  private void unzip(
      @NotNull Path zip,
      @NotNull Path dest,
      @NotNull List<@NotNull String> skipFilenames,
      @NotNull UnaryOperator<Path> filenameMapper)
      throws IOException {
    try (var zipFile = new ZipFile(zip.toFile())) {
      var rootFiles =
          zipFile.getFileHeaders().stream()
              .filter(header -> Path.of(header.getFileName()).getNameCount() == 1)
              .toList();
      var hasRootDir = rootFiles.size() == 1 && rootFiles.get(0).isDirectory();
      for (FileHeader header : zipFile.getFileHeaders()) {
        var path = Path.of(header.getFileName());
        // skip directories to avoid creating unnecessary directories with weird names
        if (header.isDirectory() || skipFilenames.contains(path.getFileName().toString())) {
          continue;
        }
        path = filenameMapper.apply(path);
        zipFile.extractFile(
            header,
            dest.toString(),
            (hasRootDir ? path.subpath(1, path.getNameCount()) : path).toString());
      }
    }
  }

  // skipFilenames must be directly under root
  private void zip(
      @NotNull Path target, @NotNull Path directory, @NotNull List<@NotNull String> skipFilenames)
      throws IOException {
    try (var zip = new ZipFile(target.toFile())) {
      List<Path> list;
      try (var stream = Files.list(directory)) {
        list = stream.toList();
      }
      for (var element : list) {
        if (skipFilenames.contains(element.getFileName().toString())) {
          continue;
        }
        if (Files.isDirectory(element)) {
          zip.addFolder(element.toFile());
        } else {
          zip.addFile(element.toFile());
        }
      }
    }
  }

  @SuppressWarnings({"SameParameterValue", "NestedAssignment"})
  private void runExe(
      @NotNull String exeFilename,
      @NotNull Path workingDir,
      @NotNull Predicate<? super String> destroyPredicate)
      throws IOException {
    var process =
        // need to be absolute path
        new ProcessBuilder(workingDir.resolve(exeFilename).toString())
            .directory(workingDir.toFile())
            .redirectErrorStream(true)
            .start();

    try (var reader = process.inputReader()) {
      String line;
      while ((line = reader.readLine()) != null) {
        System.out.println(line);
        // destroy process when it is done because it may wait for user input and won't be null
        if (destroyPredicate.test(line)) {
          process.destroy();
          break;
        }
      }
    }
  }
}
