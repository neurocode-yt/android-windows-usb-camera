"""Download decoded NV12 into the webcam's existing shared-memory buffers."""

import ctypes as ct


class CudaError(RuntimeError):
    pass


class Copy2D(ct.Structure):
    _fields_ = [
        ("src_x", ct.c_size_t), ("src_y", ct.c_size_t), ("src_type", ct.c_int),
        ("src_host", ct.c_void_p), ("src_device", ct.c_uint64), ("src_array", ct.c_void_p),
        ("src_pitch", ct.c_size_t),
        ("dst_x", ct.c_size_t), ("dst_y", ct.c_size_t), ("dst_type", ct.c_int),
        ("dst_host", ct.c_void_p), ("dst_device", ct.c_uint64), ("dst_array", ct.c_void_p),
        ("dst_pitch", ct.c_size_t), ("width", ct.c_size_t), ("height", ct.c_size_t),
    ]


class CudaCopy:
    def __init__(self, address, allocation_bytes):
        library = ct.WinDLL("nvcuda.dll")
        self.init = self.bind(library, "cuInit", ct.c_uint)
        self.get_device = self.bind(library, "cuDeviceGet", ct.POINTER(ct.c_int), ct.c_int)
        self.retain = self.bind(library, "cuDevicePrimaryCtxRetain", ct.POINTER(ct.c_void_p), ct.c_int)
        self.release = self.bind(library, "cuDevicePrimaryCtxRelease_v2", ct.c_int)
        self.push = self.bind(library, "cuCtxPushCurrent_v2", ct.c_void_p)
        self.pop = self.bind(library, "cuCtxPopCurrent_v2", ct.POINTER(ct.c_void_p))
        self.register = self.bind(library, "cuMemHostRegister_v2", ct.c_void_p, ct.c_size_t, ct.c_uint)
        self.unregister = self.bind(library, "cuMemHostUnregister", ct.c_void_p)
        self.copy = self.bind(library, "cuMemcpy2DAsync_v2", ct.POINTER(Copy2D), ct.c_void_p)
        self.sync = self.bind(library, "cuStreamSynchronize", ct.c_void_p)

        self.address = address
        self.device = ct.c_int()
        self.context = ct.c_void_p()
        self.init(0)
        self.get_device(ct.byref(self.device), 0)
        self.retain(ct.byref(self.context), self.device)
        pushed = False
        try:
            self.push(self.context)
            pushed = True
            self.register(address, allocation_bytes, 0)
        except CudaError:
            self.release(self.device)
            raise
        finally:
            if pushed:
                self.pop(ct.byref(ct.c_void_p()))

    @staticmethod
    def bind(library, name, *argtypes):
        function = getattr(library, name)
        function.argtypes = argtypes
        function.restype = ct.c_int

        def checked(*args):
            if result := function(*args):
                raise CudaError(f"{name} returned CUDA error {result}")

        return checked

    def download(self, frame, destination, width, height):
        self.push(self.context)
        try:
            for plane, rows in zip(frame.planes, (height, height // 2)):
                operation = Copy2D(src_type=2, src_device=plane.buffer_ptr, src_pitch=plane.line_size,
                                   dst_type=1, dst_host=destination, dst_pitch=width, width=width, height=rows)
                self.copy(ct.byref(operation), None)
                destination += rows * width
            self.sync(None)
        finally:
            self.pop(ct.byref(ct.c_void_p()))

    def close(self):
        self.push(self.context)
        try:
            self.unregister(self.address)
        finally:
            self.pop(ct.byref(ct.c_void_p()))
            self.release(self.device)
