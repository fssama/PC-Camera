#include "pch.h"
#include "Tools.h"
#include "FrameGenerator.h"

#include <algorithm>

void FrameGenerator::Reset() noexcept
{
    _pipe.reset();
    _retryAt = 0;
    _deliverAt = 0;
}

bool FrameGenerator::Exchange(bool write, BYTE* data, DWORD size, ULONGLONG deadline) noexcept
{
    while (size)
    {
        const auto now = GetTickCount64();
        if (now >= deadline) return false;
        OVERLAPPED io{};
        io.hEvent = _ioEvent.get();
        ResetEvent(io.hEvent);
        DWORD done = 0;
        const BOOL completed = write
            ? WriteFile(_pipe.get(), data, size, &done, &io)
            : ReadFile(_pipe.get(), data, size, &done, &io);
        if (!completed)
        {
            if (GetLastError() != ERROR_IO_PENDING) return false;
            if (WaitForSingleObject(io.hEvent, static_cast<DWORD>(deadline - now)) != WAIT_OBJECT_0)
            {
                CancelIoEx(_pipe.get(), &io);
                GetOverlappedResult(_pipe.get(), &io, &done, TRUE);
                return false;
            }
            if (!GetOverlappedResult(_pipe.get(), &io, &done, FALSE)) return false;
        }
        if (done == 0) return false;
        data += done;
        size -= done;
    }
    return true;
}

bool FrameGenerator::ReadFrame() noexcept
{
    const auto now = GetTickCount64();
    if (!_pipe)
    {
        if (now < _retryAt) return false;
        _retryAt = now + 250;
        _pipe.reset(CreateFileW(LR"(\\.\pipe\PcCamera.Frame.2cbecf3b)",
            FILE_READ_DATA | FILE_WRITE_DATA | SYNCHRONIZE, 0, nullptr, OPEN_EXISTING,
            FILE_FLAG_OVERLAPPED | SECURITY_SQOS_PRESENT | SECURITY_IDENTIFICATION, nullptr));
        if (!_pipe) return false;
    }
    if (!_ioEvent) _ioEvent.reset(CreateEventW(nullptr, TRUE, FALSE, nullptr));
    BYTE request = 1;
    const auto deadline = now + 70;
    if (_ioEvent && Exchange(true, &request, 1, deadline) &&
        Exchange(false, _pixels.data(), static_cast<DWORD>(_pixels.size()), deadline))
        return true;
    _pipe.reset();
    return false;
}

HRESULT FrameGenerator::Generate(IMFSample* sample, REFGUID format) noexcept
{
    const auto now = GetTickCount64();
    if (_deliverAt > now) Sleep(static_cast<DWORD>(_deliverAt - now));
    _deliverAt = GetTickCount64() + 32;

    if (!ReadFrame()) std::fill(_pixels.begin(), _pixels.end(), 0);
    wil::com_ptr_nothrow<IMFMediaBuffer> mediaBuffer;
    RETURN_IF_FAILED(sample->GetBufferByIndex(0, &mediaBuffer));
    wil::com_ptr_nothrow<IMF2DBuffer2> buffer;
    RETURN_IF_FAILED(mediaBuffer->QueryInterface(IID_PPV_ARGS(&buffer)));
    BYTE* scanline = nullptr;
    BYTE* start = nullptr;
    LONG pitch = 0;
    DWORD length = 0;
    RETURN_IF_FAILED(buffer->Lock2DSize(MF2DBuffer_LockFlags_Write, &scanline, &pitch, &start, &length));
    HRESULT result = E_INVALIDARG;
    if (format == MFVideoFormat_NV12 && pitch >= CameraWidth &&
        static_cast<ULONGLONG>(pitch) * CameraHeight * 3 / 2 <= length)
    {
        result = RGB32ToNV12(_pixels.data(), static_cast<ULONG>(_pixels.size()), CameraWidth * 4,
            CameraWidth, CameraHeight, scanline, length, pitch);
    }
    else if (format == MFVideoFormat_RGB32 && (pitch >= static_cast<LONG>(CameraWidth * 4) ||
        pitch <= -static_cast<LONG>(CameraWidth * 4)) &&
        static_cast<ULONGLONG>(pitch < 0 ? -static_cast<LONGLONG>(pitch) : pitch) * CameraHeight <= length)
    {
        for (UINT row = 0; row < CameraHeight; row++)
            CopyMemory(scanline + static_cast<ptrdiff_t>(row) * pitch,
                _pixels.data() + row * CameraWidth * 4, CameraWidth * 4);
        result = S_OK;
    }
    buffer->Unlock2D();
    if (FAILED(result)) return result;
    RETURN_IF_FAILED(mediaBuffer->SetCurrentLength(format == MFVideoFormat_NV12
        ? CameraWidth * CameraHeight * 3 / 2 : CameraWidth * CameraHeight * 4));
    RETURN_IF_FAILED(sample->SetSampleTime(MFGetSystemTime()));
    return sample->SetSampleDuration(333333);
}
