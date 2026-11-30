#include "pch.h"
#include "Tools.h"

static wil::com_ptr_nothrow<IMFVirtualCamera> camera;
static bool foundationStarted;

extern "C" HRESULT __stdcall StopPcVirtualCamera()
{
    HRESULT hr = S_OK;
    if (camera)
    {
        hr = camera->Remove();
        camera.reset();
    }
    if (foundationStarted)
    {
        MFShutdown();
        foundationStarted = false;
    }
    return hr;
}

extern "C" HRESULT __stdcall StartPcVirtualCamera()
{
    if (camera) return S_OK;
    HRESULT hr = MFStartup(MF_VERSION);
    if (FAILED(hr)) return hr;
    foundationStarted = true;
    hr = MFCreateVirtualCamera(MFVirtualCameraType_SoftwareCameraSource,
        MFVirtualCameraLifetime_Session, MFVirtualCameraAccess_CurrentUser,
        L"\u7535\u8111\u6444\u50cf\u5934", L"{DF8B14D3-47F2-4630-8B9B-2CBCF3B5EE71}",
        nullptr, 0, &camera);
    if (SUCCEEDED(hr)) hr = camera->Start(nullptr);
    if (FAILED(hr)) StopPcVirtualCamera();
    return hr;
}
