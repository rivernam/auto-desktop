#include <gdk/gdkx.h>
#include <gtk/gtk.h>
#include <stdio.h>
#include <unistd.h>

static GtkWidget *window;
static GtkWidget *button;
static GtkWidget *entry;
static GtkWidget *swatch;
static const char *state_path;
static unsigned clicks;

static void write_bounds(FILE *output, const char *name, GtkWidget *widget) {
    int root_x, root_y, x, y;
    GtkAllocation allocation;
    gdk_window_get_origin(gtk_widget_get_window(window), &root_x, &root_y);
    if (!gtk_widget_translate_coordinates(widget, window, 0, 0, &x, &y))
        return;
    gtk_widget_get_allocation(widget, &allocation);
    fprintf(output, ",\"%s\":{\"x\":%d,\"y\":%d,\"width\":%d,\"height\":%d}",
            name, root_x + x, root_y + y, allocation.width, allocation.height);
}

static gboolean publish(gpointer ignored) {
    (void)ignored;
    char *temporary = g_strconcat(state_path, ".tmp", NULL);
    FILE *output = fopen(temporary, "w");
    if (!output)
        g_error("Could not write fixture state");
    /* The runner types a known ASCII stimulus. Encode all bytes so the file remains valid JSON. */
    GdkWindow *surface = gtk_widget_get_window(window);
    gboolean ewmh = gdk_x11_screen_supports_net_wm_hint(gtk_widget_get_screen(window),
                                                       gdk_atom_intern_static_string("_NET_ACTIVE_WINDOW"));
    fprintf(output, "{\"pid\":%ld,\"windowId\":\"x11:%lu\",\"wmReady\":%s,\"clicks\":%u,\"textBytes\":[",
            (long)getpid(), (unsigned long)gdk_x11_window_get_xid(surface), ewmh ? "true" : "false", clicks);
    const unsigned char *text = (const unsigned char *)gtk_entry_get_text(GTK_ENTRY(entry));
    for (size_t i = 0; text[i]; ++i)
        fprintf(output, "%s%u", i ? "," : "", text[i]);
    fputc(']', output);
    GdkSeat *seat = gdk_display_get_default_seat(gdk_display_get_default());
    int pointer_x, pointer_y;
    gdk_device_get_position(gdk_seat_get_pointer(seat), NULL, &pointer_x, &pointer_y);
    fprintf(output, ",\"pointer\":{\"x\":%d,\"y\":%d}", pointer_x, pointer_y);
    write_bounds(output, "button", button);
    write_bounds(output, "entry", entry);
    write_bounds(output, "black", swatch);
    fputs("}\n", output);
    if (fclose(output) != 0 || rename(temporary, state_path) != 0)
        g_error("Could not publish fixture state");
    g_free(temporary);
    return G_SOURCE_CONTINUE;
}

static void clicked(GtkWidget *widget, gpointer ignored) {
    (void)widget;
    (void)ignored;
    ++clicks;
}

static gboolean draw_black(GtkWidget *widget, cairo_t *paint, gpointer ignored) {
    (void)widget;
    (void)ignored;
    cairo_set_source_rgb(paint, 0, 0, 0);
    cairo_paint(paint);
    return TRUE;
}

int main(int argc, char **argv) {
    if (argc != 2)
        return 2;
    state_path = argv[1];
    gtk_init(&argc, &argv);
    window = gtk_window_new(GTK_WINDOW_TOPLEVEL);
    gtk_window_set_title(GTK_WINDOW(window), "Desktop X11 fixture");
    gtk_window_set_default_size(GTK_WINDOW(window), 440, 280);
    gtk_window_set_position(GTK_WINDOW(window), GTK_WIN_POS_CENTER);
    g_signal_connect(window, "destroy", G_CALLBACK(gtk_main_quit), NULL);

    GtkWidget *layout = gtk_box_new(GTK_ORIENTATION_VERTICAL, 12);
    gtk_container_set_border_width(GTK_CONTAINER(layout), 20);
    gtk_container_add(GTK_CONTAINER(window), layout);
    button = gtk_button_new_with_label("Fixture action");
    g_signal_connect(button, "clicked", G_CALLBACK(clicked), NULL);
    gtk_box_pack_start(GTK_BOX(layout), button, FALSE, FALSE, 0);
    entry = gtk_entry_new();
    atk_object_set_name(gtk_widget_get_accessible(entry), "Fixture text");
    gtk_box_pack_start(GTK_BOX(layout), entry, FALSE, FALSE, 0);
    swatch = gtk_drawing_area_new();
    gtk_widget_set_size_request(swatch, 160, 80);
    gtk_widget_set_halign(swatch, GTK_ALIGN_START);
    g_signal_connect(swatch, "draw", G_CALLBACK(draw_black), NULL);
    gtk_box_pack_start(GTK_BOX(layout), swatch, FALSE, FALSE, 0);

    gtk_widget_show_all(window);
    gtk_window_present(GTK_WINDOW(window));
    g_timeout_add(50, publish, NULL);
    gtk_main();
    return 0;
}
