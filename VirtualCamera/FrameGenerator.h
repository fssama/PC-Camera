#pragma once

#include <vector>

inline constexpr UINT CameraWidth = 640;
inline constexpr UINT CameraHeight = 480;

class FrameGenerator
{
    std::vector<BYTE> _pixels = std::vector<BYTE>(CameraWidth * CameraHeight * 4);
    wil::unique_hfile _pipe;
    wil::unique_handle _ioEvent;
    ULONGLONG _retryAt = 0;
    ULONGLONG _deliverAt = 0;

    bool Exchange(bool write, BYTE* data, DWORD size, ULONGLONG deadline) noexcept;
    bool ReadFrame() noexcept;

public:
    HRESULT Generate(IMFSample* sample, REFGUID format) noexcept;
    void Reset() noexcept;
};
