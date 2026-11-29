#include "connection.hpp"

#include <cstdio>
#include <cstdlib>
#include <csetjmp>
#include <jpeglib.h>
#include <png.h>

namespace desktop::x11 {
namespace {
std::vector<std::uint8_t> png(const ScreenFrame& frame, const std::vector<std::uint8_t>& rgb) {
    png_image image{};
    image.version = PNG_IMAGE_VERSION;
    image.width = frame.bounds.width();
    image.height = frame.bounds.height();
    image.format = PNG_FORMAT_RGB;
    png_alloc_size_t size = 0;
    if (!png_image_write_to_memory(&image, nullptr, &size, 0, rgb.data(), 0, nullptr) || size > screenMaxBytes) {
        png_image_free(&image);
        throw Error("CAPTURE_FAILED", "libpng could not size the image.");
    }
    std::vector<std::uint8_t> output(size);
    const auto written = png_image_write_to_memory(&image, output.data(), &size, 0, rgb.data(), 0, nullptr);
    png_image_free(&image);
    if (!written) throw Error("CAPTURE_FAILED", "libpng could not encode the image.");
    output.resize(size);
    return output;
}

struct JpegError {
    jpeg_error_mgr manager{};
    std::jmp_buf recovery;
};

struct JpegState {
    jpeg_compress_struct encoder{};
    JpegError error;
    unsigned char* output = nullptr;
    unsigned long size = 0;

    ~JpegState() { jpeg_destroy_compress(&encoder); std::free(output); }
};

void jpegFailure(j_common_ptr state) {
    std::longjmp(reinterpret_cast<JpegError*>(state->err)->recovery, 1);
}

std::vector<std::uint8_t> jpeg(const ScreenFrame& frame, std::vector<std::uint8_t>& rgb, int quality) {
    // Heap state survives libjpeg's setjmp; no C++ objects are constructed across the jump.
    const auto state = std::make_unique<JpegState>();
    auto& encoder = state->encoder;
    encoder.err = jpeg_std_error(&state->error.manager);
    state->error.manager.error_exit = jpegFailure;
    if (setjmp(state->error.recovery)) throw Error("CAPTURE_FAILED", "libjpeg could not encode the image.");
    jpeg_create_compress(&encoder);
    jpeg_mem_dest(&encoder, &state->output, &state->size);
    encoder.image_width = frame.bounds.width();
    encoder.image_height = frame.bounds.height();
    encoder.input_components = 3;
    encoder.in_color_space = JCS_RGB;
    jpeg_set_defaults(&encoder);
    jpeg_set_quality(&encoder, quality, TRUE);
    jpeg_start_compress(&encoder, TRUE);
    while (encoder.next_scanline < encoder.image_height) {
        JSAMPROW row = rgb.data() + encoder.next_scanline * static_cast<std::size_t>(encoder.image_width) * 3;
        jpeg_write_scanlines(&encoder, &row, 1);
    }
    jpeg_finish_compress(&encoder);
    if (state->size > screenMaxBytes) throw Error("CAPTURE_TOO_LARGE", "The encoded image exceeds its byte limit.");
    return {state->output, state->output + state->size};
}
}

std::vector<std::uint8_t> encodeScreen(ScreenFrame frame, const std::string& format, int quality) {
    std::vector<std::uint8_t> rgb(frame.pixels.size() / 4 * 3);
    for (std::size_t source = 0, dest = 0; source < frame.pixels.size(); source += 4) {
        rgb[dest++] = frame.pixels[source + 2];
        rgb[dest++] = frame.pixels[source + 1];
        rgb[dest++] = frame.pixels[source];
    }
    return format == "png" ? png(frame, rgb) : jpeg(frame, rgb, quality);
}
}
