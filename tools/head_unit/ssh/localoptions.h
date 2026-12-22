/* Civic HU (Android 4.2.2, Linux 3.1.10+): key-only login, no password code */
#define DROPBEAR_SVR_PASSWORD_AUTH 0
#define DROPBEAR_SVR_PAM_AUTH 0
#define DROPBEAR_SVR_AGENTFWD 0
#define DROPBEAR_X11FWD 0
#define DROPBEAR_PIDFILE "/data/local/tmp/ssh/dropbear.pid"
#define DEFAULT_PATH "/sbin:/vendor/bin:/system/sbin:/system/bin:/system/xbin"
#define DEFAULT_ROOT_PATH "/sbin:/vendor/bin:/system/sbin:/system/bin:/system/xbin"
#define DSS_PRIV_FILENAME "/data/local/tmp/ssh/dss_host_key"
#define RSA_PRIV_FILENAME "/data/local/tmp/ssh/rsa_host_key"
#define ECDSA_PRIV_FILENAME "/data/local/tmp/ssh/ecdsa_host_key"
#define ED25519_PRIV_FILENAME "/data/local/tmp/ssh/ed25519_host_key"
#define SFTPSERVER_PATH "/data/local/tmp/ssh/sftp-server"
