/*
 * Native Linux standalone window shell for Hunt Desktop (GTK3 + WebKit2GTK).
 * Spawns the bundled Kotlin :desktop engine privately on an ephemeral loopback port
 * (no browser tab, no URL bar) and shuts it down cleanly on window close.
 *
 * Build:
 *   gcc -O2 hunt-desktop-app.c $(pkg-config --cflags --libs gtk+-3.0 webkit2gtk-4.1) -o hunt-desktop-app
 */
#include <gtk/gtk.h>
#include <webkit2/webkit2.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <sys/wait.h>

static pid_t engine_pid = -1;

static void stop_engine(void) {
    if (engine_pid > 0) {
        kill(engine_pid, SIGTERM);
        for (int i = 0; i < 25; i++) {
            if (waitpid(engine_pid, NULL, WNOHANG) != 0) break;
            usleep(100000);
        }
        engine_pid = -1;
    }
}

int main(int argc, char **argv) {
    char bin_path[4096];
    const char *env_bin = getenv("HUNT_DESKTOP_BIN");
    if (env_bin && env_bin[0]) {
        snprintf(bin_path, sizeof(bin_path), "%s", env_bin);
    } else {
        snprintf(bin_path, sizeof(bin_path), "./desktop/build/install/hunt-desktop/bin/hunt-desktop");
    }

    int pipefd[2];
    if (pipe(pipefd) != 0) { perror("pipe"); return 1; }

    pid_t parent = getpid();
    engine_pid = fork();
    if (engine_pid == 0) {
        close(pipefd[0]);
        dup2(pipefd[1], STDOUT_FILENO);
        close(pipefd[1]);
        char ppid_buf[32];
        snprintf(ppid_buf, sizeof(ppid_buf), "%ld", (long)parent);
        execl(bin_path, bin_path, "--headless", "--port", "0", "--parent-pid", ppid_buf, (char *)NULL);
        perror("execl hunt-desktop");
        _exit(127);
    }
    close(pipefd[1]);

    FILE *fp = fdopen(pipefd[0], "r");
    char line[1024];
    char url[512] = "";
    while (fp && fgets(line, sizeof(line), fp)) {
        if (strncmp(line, "HUNT_DESKTOP_READY ", 19) == 0) {
            line[strcspn(line, "\r\n")] = '\0';
            snprintf(url, sizeof(url), "%s", line + 19);
            break;
        }
    }
    if (fp) fclose(fp);
    if (!url[0]) {
        fprintf(stderr, "Hunt Desktop engine did not become ready.\n");
        stop_engine();
        return 1;
    }

    gtk_init(&argc, &argv);
    GtkWidget *win = gtk_window_new(GTK_WINDOW_TOPLEVEL);
    gtk_window_set_title(GTK_WINDOW(win), "Hunt Desktop");
    gtk_window_set_default_size(GTK_WINDOW(win), 1380, 860);
    g_signal_connect(win, "destroy", G_CALLBACK(gtk_main_quit), NULL);

    WebKitWebView *wv = WEBKIT_WEB_VIEW(webkit_web_view_new());
    gtk_container_add(GTK_CONTAINER(win), GTK_WIDGET(wv));
    webkit_web_view_load_uri(wv, url);

    gtk_widget_show_all(win);
    gtk_main();
    stop_engine();
    return 0;
}
