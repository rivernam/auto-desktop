#include "windows/screen_capture.hpp"

#include <Windows.h>
#include <wincodec.h>
#include <wrl/client.h>

namespace desktop::windows {
namespace {
using Microsoft::WRL::ComPtr;

void check(HRESULT status) {
    if (FAILED(status)) throw Error{"CAPTURE_FAILED", "Windows Imaging Component could not encode the image."};
}

struct ComScope {
    ComScope() { check(CoInitializeEx(nullptr, COINIT_MULTITHREADED)); }
    ~ComScope() { CoUninitialize(); }
};
}

std::vector<std::uint8_t> encodeScreen(ScreenFrame screen, const std::string& format, int quality) {
    if (format == "bgrx") return std::move(screen.pixels);
    ComScope com;
    ComPtr<IWICImagingFactory> factory;
    check(CoCreateInstance(CLSID_WICImagingFactory, nullptr, CLSCTX_INPROC_SERVER,
                           IID_PPV_ARGS(factory.GetAddressOf())));
    ComPtr<IStream> stream;
    check(CreateStreamOnHGlobal(nullptr, TRUE, stream.GetAddressOf()));
    ComPtr<IWICBitmapEncoder> encoder;
    const bool jpeg = format == "jpeg";
    check(factory->CreateEncoder(jpeg ? GUID_ContainerFormatJpeg : GUID_ContainerFormatPng,
                                 nullptr, encoder.GetAddressOf()));
    check(encoder->Initialize(stream.Get(), WICBitmapEncoderNoCache));
    ComPtr<IWICBitmapFrameEncode> frame;
    ComPtr<IPropertyBag2> properties;
    check(encoder->CreateNewFrame(frame.GetAddressOf(), properties.GetAddressOf()));
    if (jpeg) {
        PROPBAG2 property{};
        wchar_t name[] = L"ImageQuality";
        property.pstrName = name;
        VARIANT value{};
        value.vt = VT_R4;
        value.fltVal = static_cast<float>(quality) / 100.0f;
        check(properties->Write(1, &property, &value));
    }
    check(frame->Initialize(properties.Get()));
    const auto width = static_cast<UINT>(screen.bounds.width());
    const auto height = static_cast<UINT>(screen.bounds.height());
    check(frame->SetSize(width, height));
    WICPixelFormatGUID pixelFormat = GUID_WICPixelFormat24bppBGR;
    check(frame->SetPixelFormat(&pixelFormat));
    ComPtr<IWICBitmap> source;
    check(factory->CreateBitmapFromMemory(width, height, GUID_WICPixelFormat32bppBGR, width * 4,
                                         static_cast<UINT>(screen.pixels.size()), screen.pixels.data(),
                                         source.GetAddressOf()));
    ComPtr<IWICFormatConverter> converter;
    check(factory->CreateFormatConverter(converter.GetAddressOf()));
    check(converter->Initialize(source.Get(), pixelFormat, WICBitmapDitherTypeNone, nullptr,
                                0, WICBitmapPaletteTypeCustom));
    check(frame->WriteSource(converter.Get(), nullptr));
    check(frame->Commit());
    check(encoder->Commit());
    STATSTG stats{};
    check(stream->Stat(&stats, STATFLAG_NONAME));
    if (stats.cbSize.QuadPart > screenMaxBytes)
        throw Error{"CAPTURE_TOO_LARGE", "The encoded image exceeds its byte limit."};
    if (stats.cbSize.QuadPart == 0) check(E_FAIL);
    check(stream->Seek(LARGE_INTEGER{}, STREAM_SEEK_SET, nullptr));
    std::vector<std::uint8_t> output(static_cast<std::size_t>(stats.cbSize.QuadPart));
    ULONG read = 0;
    check(stream->Read(output.data(), static_cast<ULONG>(output.size()), &read));
    if (read != output.size()) check(E_FAIL);
    return output;
}
}
