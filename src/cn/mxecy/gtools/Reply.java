package cn.mxecy.gtools;

interface Reply {
    void success(Object value);
    void error(String name, String message);
}
